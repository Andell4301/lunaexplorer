package fusefrontend

import (
	"path"
	"syscall"

	"golang.org/x/sys/unix"

	"libgocryptfs/v2/internal/nametransform"
	"libgocryptfs/v2/internal/syscallcompat"
)

// Lookup - FUSE call for discovering a file.
func (rn *RootNode) Lookup(name string) (*syscall.Stat_t, error) {
	dirfd, cName, err := rn.prepareAtSyscall(name)
	if err != nil {
		return nil, err
	}
	defer syscall.Close(dirfd)

	// Get device number and inode number into `st`
	st, err := syscallcompat.Fstatat2(dirfd, cName, unix.AT_SYMLINK_NOFOLLOW)
	if err != nil {
		return nil, err
	}

	if isRegular(st.Mode) {
		st.Size = int64(rn.contentEnc.CipherSizeToPlainSize(uint64(st.Size)))
	}

	return st, nil
}

// Unlink - FUSE call. Delete a file.
//
// Symlink-safe through use of Unlinkat().
func (rn *RootNode) Unlink(name string) (err error) {
	dirfd, cName, err := rn.prepareAtSyscall(name)
	if err != nil {
		return
	}
	defer syscall.Close(dirfd)

	// Delete content
	err = syscallcompat.Unlinkat(dirfd, cName, 0)
	if err != nil {
		return err
	}
	// Delete ".name" file
	if !rn.args.PlaintextNames && nametransform.IsLongContent(cName) {
		if nametransform.DeleteLongNameAt(dirfd, cName) != nil {
			return unix.EIO
		}
	}
	return err
}

// Rename - FUSE call.
// This function is called on the PARENT DIRECTORY of `name`.
//
// Symlink-safe through Renameat().
func (rn *RootNode) Rename(name string, newName string, replace bool) (err error) {
	dirfd, cName, err := rn.prepareAtSyscall(name)
	if err != nil {
		return
	}
	defer syscall.Close(dirfd)

	dirfd2, cName2, err := rn.prepareAtSyscall(newName)
	if err != nil {
		return
	}
	defer syscall.Close(dirfd2)
	// Flush the destination entry before confirming publication to a move.
	defer func() {
		if err == nil && (syscallcompat.SyncDirectoryAt(dirfd2) != nil ||
			(path.Dir(name) != path.Dir(newName) && syscallcompat.SyncDirectoryAt(dirfd) != nil)) {
			err = unix.EIO
		}
	}()

	linked := false
	rename := func() error {
		if replace {
			return syscallcompat.Renameat(dirfd, cName, dirfd2, cName2)
		}
		err := unix.Renameat2(dirfd, cName, dirfd2, cName2, unix.RENAME_NOREPLACE)
		if err != unix.EINVAL && err != unix.ENOSYS && err != unix.EOPNOTSUPP {
			return err
		}
		// A hard link also publishes exclusively on filesystems with no RENAME_NOREPLACE.
		st, err := syscallcompat.Fstatat2(dirfd, cName, unix.AT_SYMLINK_NOFOLLOW)
		if err != nil {
			return err
		}
		if !isRegular(st.Mode) {
			return unix.ENOTSUP
		}
		if err := unix.Linkat(dirfd, cName, dirfd2, cName2, 0); err != nil {
			if err == unix.EPERM || err == unix.EOPNOTSUPP || err == unix.ENOSYS {
				return unix.ENOTSUP
			}
			return err
		}
		linked = true
		source, srcErr := syscallcompat.Fstatat2(dirfd, cName, unix.AT_SYMLINK_NOFOLLOW)
		dest, dstErr := syscallcompat.Fstatat2(dirfd2, cName2, unix.AT_SYMLINK_NOFOLLOW)
		if srcErr != nil || dstErr != nil || source.Dev != st.Dev || source.Ino != st.Ino || dest.Dev != st.Dev || dest.Ino != st.Ino {
			return unix.EIO
		}
		if err := unix.Unlinkat(dirfd, cName, 0); err != nil {
			return unix.EIO
		}
		return nil
	}
	// Easy case.
	if rn.args.PlaintextNames {
		err = rename()
		return
	}
	// Long destination file name: create .name file
	nameFileAlreadyThere := false
	if nametransform.IsLongContent(cName2) {
		err = rn.nameTransform.WriteLongNameAt(dirfd2, cName2, newName)
		// An existing destination sidecar must describe the same encrypted name.
		if err == syscall.EEXIST {
			stored, readErr := nametransform.ReadLongNameAt(dirfd2, cName2)
			if readErr != nil || rn.nameTransform.HashLongName(stored) != cName2 {
				return syscall.EIO
			}
			nameFileAlreadyThere = true
		} else if err != nil {
			return err
		}
	}
	// Actual rename
	err = rename()

	if err != nil {
		if !linked && definiteNamespaceFailure(err) && nametransform.IsLongContent(cName2) && !nameFileAlreadyThere {
			// Roll back .name creation unless the .name file was already there
			if nametransform.DeleteLongNameAt(dirfd2, cName2) != nil {
				return unix.EIO
			}
		}
		return err
	}
	if nametransform.IsLongContent(cName) {
		if nametransform.DeleteLongNameAt(dirfd, cName) != nil {
			return unix.EIO
		}
	}
	return nil
}

// An I/O error may follow publication. Keep the sidecar if the outcome is unknown.
func definiteNamespaceFailure(err error) bool {
	switch err {
	case unix.EEXIST, unix.ENOTEMPTY, unix.ENOENT, unix.ENOTDIR, unix.EISDIR,
		unix.EINVAL, unix.ENAMETOOLONG, unix.EACCES, unix.EPERM, unix.EROFS,
		unix.ENOTSUP, unix.ENOSYS, unix.EXDEV:
		return true
	}
	return false
}
