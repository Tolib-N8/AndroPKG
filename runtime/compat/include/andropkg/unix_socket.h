// andropkg: names of Unix sockets as Linux has them, on Darwin.
//
// Linux has an "abstract" namespace: names that are no files and go with their socket. Darwin hasn't,
// and its paths end at 103 bytes, which a file deep in an iOS container exceeds. Both kinds live as
// short files in $TMPDIR here; whoever asks for a socket's name gets the one the app gave.
//
// `name` is what follows the family in a Linux sockaddr_un: a path (`len` bytes, or up to a 0), or a
// 0 byte and then an abstract name.
#pragma once
#include <stddef.h>
#include <sys/socket.h>
#include <sys/un.h>

#ifdef __cplusplus
extern "C" {
#endif
/// bind(2) and connect(2): 0, or -1 with errno (Darwin's).
int andropkg_unix_bind(int fd, const char* name, size_t len);
int andropkg_unix_connect(int fd, const char* name, size_t len);
/// Where a datagram to `name` goes.
int andropkg_unix_address(const char* name, size_t len, struct sockaddr_un* out);
/// The name of an address that getsockname(2), accept(2), ... gave: its length, 0 for none. A path isn't
/// ended by a 0.
size_t andropkg_unix_name(const struct sockaddr_un* address, char* out, size_t size);
#ifdef __cplusplus
}
#endif
