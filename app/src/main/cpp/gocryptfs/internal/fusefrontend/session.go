package fusefrontend

import (
	"libgocryptfs/v2/internal/contentenc"
	"syscall"
)

func (rn *RootNode) Close() {
	rn.nameTransform = nil
	rn.contentEnc.Wipe()
	rn.contentEnc = nil
}

func (f *File) Sync() error { return f.fd.Sync() }

func (f *File) Size(write bool) (int64, error) {
	var st syscall.Stat_t
	if err := syscall.Fstat(f.intFd(), &st); err != nil {
		return 0, err
	}
	if !isRegular(st.Mode) {
		return 0, syscall.EINVAL
	}
	if write && st.Nlink != 1 {
		return 0, syscall.EMLINK
	}
	if st.Size != 0 && st.Size <= contentenc.HeaderLen {
		return 0, syscall.EIO
	}
	size := f.rootNode.contentEnc.CipherSizeToPlainSize(uint64(st.Size))
	if f.rootNode.contentEnc.PlainSizeToCipherSize(size) != uint64(st.Size) {
		return 0, syscall.EIO
	}
	return int64(size), nil
}
