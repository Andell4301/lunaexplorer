package fusefrontend

import (
	"syscall"

	"libgocryptfs/v2/internal/nametransform"
	"libgocryptfs/v2/internal/syscallcompat"
)

// Open - FUSE call. Open already-existing file.
//
// Symlink-safe through Openat().
func (rn *RootNode) Open(path string, flags uint32) (fh *File, err error) {
	dirfd, cName, err := rn.prepareAtSyscall(path)
	if err != nil {
		return
	}
	defer syscall.Close(dirfd)

	newFlags := rn.mangleOpenFlags(flags)

	// Open backing file
	fd, err := syscallcompat.OpenRegularAt(dirfd, cName, newFlags)
	if err != nil {
		return
	}
	return NewFile(path, fd, cName, rn)
}

// Create - FUSE call. Creates a new file.
//
// Symlink-safe through the use of Openat().
func (rn *RootNode) Create(name string, flags uint32, mode uint32) (fh *File, err error) {
	dirfd, cName, err := rn.prepareAtSyscall(name)
	if err != nil {
		return
	}
	defer syscall.Close(dirfd)

	fd := -1
	newFlags := rn.mangleOpenFlags(flags)
	// Handle long file name
	if !rn.args.PlaintextNames && nametransform.IsLongContent(cName) {
		// Create ".name"
		err = rn.nameTransform.WriteLongNameAt(dirfd, cName, name)
		if err != nil {
			return nil, err
		}
		// Create content
		fd, err = syscallcompat.Openat(dirfd, cName, newFlags|syscall.O_CREAT|syscall.O_EXCL, mode)
		if err != nil && definiteNamespaceFailure(err) && nametransform.DeleteLongNameAt(dirfd, cName) != nil {
			return nil, syscall.EIO
		}
	} else {
		// Create content, normal (short) file name
		fd, err = syscallcompat.Openat(dirfd, cName, newFlags|syscall.O_CREAT|syscall.O_EXCL, mode)
	}
	if err != nil {
		return nil, err
	}
	if syscallcompat.SyncDirectoryAt(dirfd) != nil {
		syscall.Close(fd)
		return nil, syscall.EIO
	}
	return NewFile(name, fd, cName, rn)
}
