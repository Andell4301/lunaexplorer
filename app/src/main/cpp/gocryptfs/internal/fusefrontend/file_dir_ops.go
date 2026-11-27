package fusefrontend

import (
	"io"
	"syscall"
	"unicode/utf8"

	"libgocryptfs/v2/internal/configfile"
	"libgocryptfs/v2/internal/nametransform"
	"libgocryptfs/v2/internal/syscallcompat"
)

func (rn *RootNode) OpendirHandle(path string) (*File, error) {
	dirfd, cName, err := rn.prepareAtSyscall(path)
	if err != nil {
		return nil, err
	}
	defer syscall.Close(dirfd)
	fd, err := syscallcompat.Openat(dirfd, cName, syscall.O_RDONLY|syscall.O_DIRECTORY|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return nil, err
	}
	var iv []byte
	if !rn.args.PlaintextNames {
		iv, err = rn.nameTransform.ReadDirIVAt(fd)
		if err != nil {
			syscall.Close(fd)
			return nil, err
		}
	}
	f, err := NewFile(path, fd, cName, rn)
	if err != nil {
		return nil, err
	}
	f.dirHandle = &DirHandle{dirIV: iv, isRootDir: path == "/"}
	return f, nil
}

type DirHandle struct {
	dirIV     []byte
	isRootDir bool
}

const DirBatchSize = 128

func (f *File) ReadDirNames(dst []byte) (int, error) {
	f.fdLock.Lock()
	defer f.fdLock.Unlock()
	names, err := f.fd.Readdirnames(DirBatchSize)
	if err == io.EOF {
		return 0, io.EOF
	}
	if err != nil {
		return 0, err
	}
	n := 0
	for _, physical := range names {
		name, err := f.plainName(physical)
		if err != nil {
			return 0, err
		}
		if name == "" {
			continue
		}
		if !utf8.ValidString(name) || nametransform.IsValidName(name) != nil {
			return 0, syscall.EIO
		}
		if n+len(name)+1 > len(dst) {
			return 0, syscall.EMSGSIZE
		}
		n += copy(dst[n:], name)
		dst[n] = 0
		n++
	}
	return n, nil
}

func (f *File) plainName(physical string) (string, error) {
	if f.dirHandle.isRootDir && physical == configfile.ConfDefaultName {
		return "", nil
	}
	if f.rootNode.args.PlaintextNames {
		return physical, nil
	}
	if !f.rootNode.args.DeterministicNames && physical == nametransform.DirIVFilename {
		return "", nil
	}
	encoded := physical
	if f.rootNode.args.LongNames {
		switch nametransform.NameType(physical) {
		case nametransform.LongNameFilename:
			return "", nil
		case nametransform.LongNameContent:
			name, err := nametransform.ReadLongNameAt(f.intFd(), physical)
			if err != nil {
				return "", err
			}
			encoded = name
		}
	}
	transform := f.rootNode.nameTransform
	name, err := transform.DecryptName(encoded, f.dirHandle.dirIV)
	if err != nil {
		return "", err
	}
	// A listed name must address the same ciphertext entry on lookup.
	diskName, err := transform.EncryptAndHashName(name, f.dirHandle.dirIV)
	if err != nil || diskName != physical {
		return "", syscall.EIO
	}
	return name, nil
}
