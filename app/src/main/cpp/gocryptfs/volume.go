package main

/*
#include <stdlib.h>
#include <stdint.h>
*/
import "C"

import (
	"bytes"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"runtime/cgo"
	"strings"
	"syscall"
	"unsafe"

	"golang.org/x/sys/unix"
	"libgocryptfs/v2/internal/configfile"
	"libgocryptfs/v2/internal/contentenc"
	"libgocryptfs/v2/internal/cryptocore"
	"libgocryptfs/v2/internal/fusefrontend"
	"libgocryptfs/v2/internal/nametransform"
)

type volume struct {
	dir    *os.File
	root   *fusefrontend.RootNode
	config []byte
}

func errno(err error) C.longlong {
	if err == nil {
		return 0
	}
	var e syscall.Errno
	if errors.As(err, &e) {
		return -C.longlong(e)
	}
	return -C.longlong(syscall.EIO)
}

func openBacking(path string) (int, error) {
	return unix.Open(path, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
}

func unlockMasterKey(cfg *configfile.ConfFile, password []byte) ([]byte, error) {
	if cfg.IsFeatureFlagSet(configfile.FlagFIDO2) {
		return nil, syscall.ENOTSUP
	}
	master, _, err := cfg.DecryptMasterKey(password, false)
	if err != nil {
		clear(master)
		return nil, syscall.EACCES
	}
	if len(master) != cryptocore.KeyLen {
		clear(master)
		return nil, syscall.EINVAL
	}
	return master, nil
}

func openVolume(path string, password []byte, create bool) (*volume, error) {
	fd, err := openBacking(path)
	if err != nil {
		return nil, err
	}
	// JNI lends the path bytes only for the mount call.
	dir := os.NewFile(uintptr(fd), strings.Clone(path))
	success := false
	defer func() {
		if !success {
			dir.Close()
		}
	}()
	if err = unix.Flock(fd, unix.LOCK_EX|unix.LOCK_NB); err != nil {
		return nil, err
	}
	rootPath := fmt.Sprintf("/proc/self/fd/%d", fd)
	cfgPath := filepath.Join(rootPath, configfile.ConfDefaultName)
	if create {
		if _, err := dir.Readdirnames(1); err != io.EOF {
			if err == nil {
				return nil, syscall.ENOTEMPTY
			}
			return nil, err
		}
		if err := configfile.Create(&configfile.CreateArgs{Filename: cfgPath, Creator: "Luna Explorer", Password: password}, nil); err != nil {
			return nil, err
		}
		if err := nametransform.WriteDirIVAt(fd); err != nil {
			return nil, err
		}
		if err := dir.Sync(); err != nil {
			return nil, err
		}
	}
	config, err := configfile.ReadAt(fd, configfile.ConfDefaultName)
	if err != nil {
		return nil, err
	}
	cfg, err := configfile.Parse(cfgPath, config)
	if err != nil {
		return nil, err
	}
	master, err := unlockMasterKey(cfg, password)
	if err != nil {
		return nil, err
	}
	defer clear(master)
	backend, err := cfg.ContentEncryption()
	if err != nil {
		return nil, err
	}
	core := cryptocore.New(master, backend, backend.NonceSize*8, cfg.IsFeatureFlagSet(configfile.FlagHKDF))
	contents := contentenc.New(core, contentenc.DefaultBS)
	args := fusefrontend.Args{Cipherdir: rootPath, PlaintextNames: cfg.IsFeatureFlagSet(configfile.FlagPlaintextNames),
		LongNames: cfg.IsFeatureFlagSet(configfile.FlagLongNames), DeterministicNames: !cfg.IsFeatureFlagSet(configfile.FlagDirIV)}
	names := nametransform.New(core.EMECipher, args.LongNames, cfg.LongNameMax, cfg.IsFeatureFlagSet(configfile.FlagRaw64), nil, args.DeterministicNames)
	v := &volume{dir, fusefrontend.NewRootNode(args, contents, names), config}
	// Read the root IV before exposing the volume as unlocked.
	list, err := v.root.OpendirHandle("/")
	if err != nil {
		v.root.Close()
		return nil, err
	}
	err = list.Release()
	if err != nil {
		v.root.Close()
		return nil, err
	}
	success = true
	return v, nil
}

//export lv_mount
func lv_mount(path string, password []byte, create bool) C.longlong {
	v, err := openVolume(path, password, create)
	if err != nil {
		return errno(err)
	}
	return C.longlong(cgo.NewHandle(v))
}

//export lv_verify_password
func lv_verify_password(h C.longlong, password []byte) C.longlong {
	v := cgo.Handle(h).Value().(*volume)
	fd, err := openBacking(v.dir.Name())
	if err != nil {
		return errno(err)
	}
	defer unix.Close(fd)
	current, err := configfile.ReadAt(fd, configfile.ConfDefaultName)
	if err != nil {
		return errno(err)
	}
	if !bytes.Equal(current, v.config) {
		return -C.longlong(syscall.ESTALE)
	}
	cfg, err := configfile.Parse(configfile.ConfDefaultName, v.config)
	if err != nil {
		return errno(err)
	}
	master, err := unlockMasterKey(cfg, password)
	clear(master)
	return errno(err)
}

//export lv_config
func lv_config(h C.longlong, dst []byte) C.int {
	config := cgo.Handle(h).Value().(*volume).config
	copy(dst, config)
	return C.int(len(config))
}

//export lv_config_digest
func lv_config_digest(path string, dst []byte) C.longlong {
	fd, err := openBacking(path)
	if err != nil {
		return errno(err)
	}
	defer unix.Close(fd)
	config, err := configfile.ReadAt(fd, configfile.ConfDefaultName)
	if err != nil {
		return errno(err)
	}
	sum := sha256.Sum256(config)
	copy(dst, sum[:])
	return 0
}

//export lv_known_rename
func lv_known_rename(h C.longlong) bool {
	v := cgo.Handle(h).Value().(*volume)
	var st unix.Statfs_t
	if unix.Fstatfs(int(v.dir.Fd()), &st) != nil {
		return false
	}
	switch uint32(st.Type) {
	case unix.EXT4_SUPER_MAGIC, unix.F2FS_SUPER_MAGIC, unix.TMPFS_MAGIC, unix.XFS_SUPER_MAGIC, unix.BTRFS_SUPER_MAGIC, unix.OVERLAYFS_SUPER_MAGIC:
		return true
	}
	return false
}

//export lv_lock
func lv_lock(h C.longlong) {
	handle := cgo.Handle(h)
	v := handle.Value().(*volume)
	v.root.Close()
	v.dir.Close()
	clear(v.config)
	handle.Delete()
}

//export lv_stat
func lv_stat(h C.longlong, path string, values *C.longlong) C.longlong {
	v := cgo.Handle(h).Value().(*volume)
	st, err := v.root.Lookup(path)
	if err != nil {
		return errno(err)
	}
	data := unsafe.Slice(values, 7)
	data[0], data[1], data[2] = C.longlong(st.Mode), C.longlong(st.Size), C.longlong(st.Ino)
	data[3], data[4] = C.longlong(st.Mtim.Sec), C.longlong(st.Mtim.Nsec)
	data[5], data[6] = C.longlong(st.Ctim.Sec), C.longlong(st.Ctim.Nsec)
	return 0
}

//export lv_opendir
func lv_opendir(h C.longlong, path string) C.longlong {
	v := cgo.Handle(h).Value().(*volume)
	directory, err := v.root.OpendirHandle(path)
	if err != nil {
		return errno(err)
	}
	return C.longlong(cgo.NewHandle(directory))
}

//export lv_readdir
func lv_readdir(h C.longlong, dst []byte) C.longlong {
	directory := cgo.Handle(h).Value().(*fusefrontend.File)
	n, err := directory.ReadDirNames(dst)
	if err == io.EOF {
		return 0
	}
	if err != nil {
		return errno(err)
	}
	return C.longlong(n + 1)
}

//export lv_create
func lv_create(h C.longlong, path string, directory bool) C.longlong {
	v := cgo.Handle(h).Value().(*volume)
	var err error
	if directory {
		err = v.root.Mkdir(path, 0700)
	} else {
		var f *fusefrontend.File
		f, err = v.root.Create(path, unix.O_RDWR, 0600)
		if err == nil {
			err = f.Sync()
			closeErr := f.Release()
			if err == nil {
				err = closeErr
			}
		}
	}
	return errno(err)
}

//export lv_delete
func lv_delete(h C.longlong, path string, directory bool) C.longlong {
	v := cgo.Handle(h).Value().(*volume)
	if directory {
		return errno(v.root.Rmdir(path))
	}
	return errno(v.root.Unlink(path))
}

//export lv_rename
func lv_rename(h C.longlong, path, dest string, replace bool) C.longlong {
	v := cgo.Handle(h).Value().(*volume)
	return errno(v.root.Rename(path, dest, replace))
}

//export lv_open
func lv_open(h C.longlong, path string, write bool, size *C.longlong) C.longlong {
	v := cgo.Handle(h).Value().(*volume)
	flags := unix.O_RDONLY
	if write {
		flags = unix.O_RDWR
	}
	f, err := v.root.Open(path, uint32(flags|unix.O_NONBLOCK))
	if err != nil {
		return errno(err)
	}
	length, err := f.Size(write)
	if err == nil && write && length != 0 {
		err = syscall.EEXIST
	}
	if err != nil {
		f.Release()
		return errno(err)
	}
	*size = C.longlong(length)
	return C.longlong(cgo.NewHandle(f))
}

//export lv_io
func lv_io(h C.longlong, buffer []byte, offset C.longlong, write bool) C.longlong {
	f := cgo.Handle(h).Value().(*fusefrontend.File)
	if offset < 0 || len(buffer) > contentenc.MAX_KERNEL_WRITE {
		return errno(syscall.EINVAL)
	}
	if len(buffer) == 0 {
		return 0
	}
	if write {
		n, err := f.Write(buffer, int64(offset))
		if err != nil {
			return errno(err)
		}
		return C.longlong(n)
	}
	out, err := f.Read(buffer, uint64(offset))
	if err != nil && err != io.EOF {
		return errno(err)
	}
	return C.longlong(len(out))
}

//export lv_close
func lv_close(h C.longlong, write bool) C.longlong {
	handle := cgo.Handle(h)
	f := handle.Value().(*fusefrontend.File)
	var err error
	if write {
		err = f.Sync()
	}
	closeErr := f.Release()
	handle.Delete()
	if err != nil {
		return errno(err)
	}
	return errno(closeErr)
}

func main() {}
