package fusefrontend

import (
	"strings"
	"syscall"

	"libgocryptfs/v2/internal/nametransform"
	"libgocryptfs/v2/internal/syscallcompat"
)

func (rn *RootNode) prepareAtSyscall(path string) (int, string, error) {
	if !strings.HasPrefix(path, "/") {
		return -1, "", syscall.EINVAL
	}
	fd, err := syscallcompat.Open(rn.args.Cipherdir, syscall.O_DIRECTORY|syscallcompat.O_PATH|syscall.O_CLOEXEC, 0)
	if err != nil {
		return -1, "", err
	}
	if path == "/" {
		return fd, ".", nil
	}
	remaining := path[1:]
	isRoot := true
	for {
		part, rest, more := strings.Cut(remaining, "/")
		if nametransform.IsValidName(part) != nil {
			syscall.Close(fd)
			return -1, "", syscall.EINVAL
		}
		if isRoot {
			if err := rn.checkRootName(fd, part); err != nil {
				syscall.Close(fd)
				return -1, "", err
			}
		}
		name := part
		if !rn.args.PlaintextNames {
			iv, err := rn.nameTransform.ReadDirIVAt(fd)
			if err != nil {
				syscall.Close(fd)
				return -1, "", err
			}
			name, err = rn.nameTransform.EncryptAndHashName(part, iv)
			if err != nil {
				syscall.Close(fd)
				return -1, "", err
			}
		}
		if !more {
			return fd, name, nil
		}
		next, err := syscallcompat.Openat(fd, name, syscall.O_NOFOLLOW|syscall.O_DIRECTORY|syscallcompat.O_PATH, 0)
		syscall.Close(fd)
		if err != nil {
			return -1, "", err
		}
		fd, remaining, isRoot = next, rest, false
	}
}
