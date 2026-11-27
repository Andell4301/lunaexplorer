package syscallcompat

import (
	"fmt"
	"io"
	"os"
	"syscall"
)

func OpenRegularAt(dirfd int, name string, flags int) (int, error) {
	// O_PATH allows checking the inode before opening it as a stream or device.
	pinned, err := Openat(dirfd, name, O_PATH|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return -1, err
	}
	defer syscall.Close(pinned)
	var stat syscall.Stat_t
	if err := syscall.Fstat(pinned, &stat); err != nil {
		return -1, err
	}
	if stat.Mode&syscall.S_IFMT != syscall.S_IFREG {
		return -1, syscall.EIO
	}
	return Open(fmt.Sprintf("/proc/self/fd/%d", pinned), (flags&^syscall.O_NOFOLLOW)|syscall.O_CLOEXEC, 0)
}

// Metadata lives beside ciphertext and may have been replaced while Luna was closed.
func ReadRegularAt(dirfd int, name string, maxSize int64) ([]byte, error) {
	fd, err := OpenRegularAt(dirfd, name, syscall.O_RDONLY|syscall.O_NONBLOCK)
	if err != nil {
		return nil, err
	}
	file := os.NewFile(uintptr(fd), "")
	defer file.Close()
	info, err := file.Stat()
	if err != nil {
		return nil, err
	}
	if info.Size() > maxSize {
		return nil, syscall.EIO
	}
	data, err := io.ReadAll(io.LimitReader(file, maxSize+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > maxSize {
		return nil, syscall.EIO
	}
	return data, nil
}
