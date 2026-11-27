package fusefrontend

import (
	"os"
	"sync"
	"syscall"

	"golang.org/x/sys/unix"

	"libgocryptfs/v2/internal/configfile"
	"libgocryptfs/v2/internal/contentenc"
	"libgocryptfs/v2/internal/nametransform"
	"libgocryptfs/v2/internal/syscallcompat"
)

// RootNode is the root of the filesystem tree of Nodes.
type RootNode struct {
	// args stores configuration arguments
	args Args
	// dirIVLock: Lock()ed if any "gocryptfs.diriv" file is modified
	// Readers must RLock() it to prevent them from seeing intermediate
	// states
	dirIVLock sync.RWMutex
	// Filename encryption helper
	nameTransform *nametransform.NameTransform
	// Content encryption helper
	contentEnc *contentenc.ContentEnc
}

func NewRootNode(args Args, c *contentenc.ContentEnc, n *nametransform.NameTransform) *RootNode {

	rn := &RootNode{
		args:          args,
		nameTransform: n,
		contentEnc:    c,
	}
	return rn
}

// mangleOpenFlags is used by Create() and Open() to convert the open flags the user
// wants to the flags we internally use to open the backing file.
// The returned flags always contain O_NOFOLLOW.
func (rn *RootNode) mangleOpenFlags(flags uint32) (newFlags int) {
	newFlags = int(flags)
	// Convert WRONLY to RDWR. We always need read access to do read-modify-write cycles.
	if (newFlags & syscall.O_ACCMODE) == syscall.O_WRONLY {
		newFlags = newFlags ^ os.O_WRONLY | os.O_RDWR
	}
	// We also cannot open the file in append mode, we need to seek back for RMW
	newFlags = newFlags &^ os.O_APPEND
	// O_DIRECT accesses must be aligned in both offset and length. Due to our
	// crypto header, alignment will be off, even if userspace makes aligned
	// accesses. Running xfstests generic/013 on ext4 used to trigger lots of
	// EINVAL errors due to missing alignment. Just fall back to buffered IO.
	newFlags = newFlags &^ syscallcompat.O_DIRECT
	// Create and Open are two separate FUSE operations, so O_CREAT should not
	// be part of the open flags.
	newFlags = newFlags &^ syscall.O_CREAT
	// We always want O_NOFOLLOW to be safe against symlink races
	newFlags |= syscall.O_NOFOLLOW
	return newFlags
}

func (rn *RootNode) checkRootName(fd int, name string) error {
	if !rn.args.PlaintextNames {
		return nil
	}
	if name == configfile.ConfDefaultName {
		return syscall.EPERM
	}
	item, err := syscallcompat.Fstatat2(fd, name, unix.AT_SYMLINK_NOFOLLOW)
	if err == syscall.ENOENT {
		return nil
	}
	if err != nil {
		return err
	}
	conf, err := syscallcompat.Fstatat2(fd, configfile.ConfDefaultName, unix.AT_SYMLINK_NOFOLLOW)
	if err != nil {
		return err
	}
	// PlaintextNames can run on a case-insensitive backing store.
	if item.Dev == conf.Dev && item.Ino == conf.Ino {
		return syscall.EPERM
	}
	return nil
}
