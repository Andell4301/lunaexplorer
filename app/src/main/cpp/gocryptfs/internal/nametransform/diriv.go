package nametransform

import (
	"bytes"
	"fmt"
	"os"

	"libgocryptfs/v2/internal/cryptocore"
	"libgocryptfs/v2/internal/syscallcompat"
)

const (
	// DirIVLen is identical to AES block size
	DirIVLen = 16
	// DirIVFilename is the filename used to store directory IV.
	// Exported because we have to ignore this name in directory listing.
	DirIVFilename = "gocryptfs.diriv"
)

// ReadDirIVAt reads "gocryptfs.diriv" from the directory that is opened as "dirfd".
// Using the dirfd makes it immune to concurrent renames of the directory.
// Retries on EINTR.
// If deterministicNames is set it returns an all-zero slice.
func (n *NameTransform) ReadDirIVAt(dirfd int) (iv []byte, err error) {
	if n.deterministicNames {
		return make([]byte, DirIVLen), nil
	}
	iv, err = syscallcompat.ReadRegularAt(dirfd, DirIVFilename, DirIVLen)
	if err != nil {
		return nil, err
	}
	if len(iv) != DirIVLen {
		return nil, fmt.Errorf("wanted %d bytes, got %d", DirIVLen, len(iv))
	}
	if bytes.Equal(iv, allZeroDirIV) {
		return nil, fmt.Errorf("diriv is all-zero")
	}
	return iv, nil
}

var allZeroDirIV = make([]byte, DirIVLen)

// WriteDirIVAt - create a new gocryptfs.diriv file in the directory opened at
// "dirfd". On error we try to delete the incomplete file.
// This function is exported because it is used from fusefrontend, main,
// and also the automated tests.
func WriteDirIVAt(dirfd int) error {
	return WriteExistingDirIVAt(dirfd, DirIVFilename, cryptocore.RandBytes(DirIVLen))
}

func WriteExistingDirIVAt(dirfd int, name string, iv []byte) error {
	fd, err := syscallcompat.Openat(dirfd, name, os.O_WRONLY|os.O_CREATE|os.O_EXCL, dirivPerms)
	if err != nil {
		return err
	}
	f := os.NewFile(uintptr(fd), "")
	_, err = f.Write(iv)
	if err == nil {
		err = f.Sync()
	}
	closeErr := f.Close()
	if err != nil {
		return err
	}
	return closeErr
}
