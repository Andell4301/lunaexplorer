package fusefrontend

// Helper functions for sparse files (files with holes)

// Will a write to plaintext offset "targetOff" create a file hole in the
// ciphertext? If yes, zero-pad the last ciphertext block.
func (f *File) writePadHole(targetOff int64) error {
	// Get the current file size.
	fi, err := f.fd.Stat()
	if err != nil {
		return err
	}
	plainSize := f.rootNode.contentEnc.CipherSizeToPlainSize(uint64(fi.Size()))
	// Appending a single byte to the file (equivalent to writing to
	// offset=plainSize) would write to "nextBlock".
	nextBlock := f.rootNode.contentEnc.PlainOffToBlockNo(plainSize)
	// targetBlock is the block the user wants to write to.
	targetBlock := f.rootNode.contentEnc.PlainOffToBlockNo(uint64(targetOff))
	// The write goes into an existing block or (if the last block was full)
	// starts a new one directly after the last block. Nothing to do.
	if targetBlock <= nextBlock {
		return nil
	}
	// The write goes past the next block. nextBlock has
	// to be zero-padded to the block boundary and (at least) nextBlock+1
	// will contain a file hole in the ciphertext.
	return f.zeroPad(plainSize)
}

// Zero-pad the file of size plainSize to the next block boundary. This is a no-op
// if the file is already block-aligned.
func (f *File) zeroPad(plainSize uint64) error {
	lastBlockLen := plainSize % f.rootNode.contentEnc.PlainBS()
	if lastBlockLen == 0 {
		// Already block-aligned
		return nil
	}
	missing := f.rootNode.contentEnc.PlainBS() - lastBlockLen
	pad := make([]byte, missing)
	_, err := f.doWrite(pad, int64(plainSize))
	return err
}
