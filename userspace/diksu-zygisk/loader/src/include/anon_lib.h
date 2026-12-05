#ifndef ANON_LIB_H
#define ANON_LIB_H

#include <stddef.h>

/* DikSU: copy a module into an anonymous memfd and return an openable path.
 *
 * The returned string (e.g. "/proc/self/fd/42") keeps the library's origin out
 * of the process maps: loading the real path would advertise the module's
 * location under /data/adb in every injected process. `*out_fd` receives the
 * memfd, which the caller must keep open for as long as the library stays
 * mapped.
 *
 * Returns NULL on failure; the caller is then expected to fall back to the
 * real path so a module that would otherwise work still loads.
 */
char *di_anon_lib_path(int source_fd, const char *tag, size_t index, int *out_fd);

#endif /* ANON_LIB_H */
