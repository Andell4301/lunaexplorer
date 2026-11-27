package fusefrontend

import "syscall"

func isRegular(mode uint32) bool { return (mode & syscall.S_IFMT) == syscall.S_IFREG }
