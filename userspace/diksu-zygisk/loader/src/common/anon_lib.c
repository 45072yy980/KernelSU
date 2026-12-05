/* DikSU: load a Zygisk module through an anonymous in-memory file.
 *
 * Why: csoloader mmaps each PT_LOAD segment straight from the module's real
 * file, so /proc/<pid>/maps shows
 *   /data/adb/modules/<id>/zygisk/arm64-v8a.so
 * for every injected process. That single line is enough for a detector to
 * find both that Zygisk exists and which modules are loaded — the module name
 * is right there in the path.
 *
 * Loading through a memfd keeps the bytes identical but removes the path:
 * maps then shows "/memfd:diksu-zgx-<n> (deleted)", which reveals neither the
 * module id nor the fact that it came from /data/adb.
 *
 * memfd_create is API 30+; this build targets API 25, so go through syscall
 * directly (the kernel has supported it since 3.17 and this project requires
 * 4.9+).
 */
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <unistd.h>

#include "logging.h"

/* Stage `source_fd` into a sealed memfd and return an openable path.
 * The caller owns both the returned string and *out_fd. */
char *di_anon_lib_path(int source_fd, const char *tag, size_t index, int *out_fd);

#ifndef MFD_CLOEXEC
  #define MFD_CLOEXEC 0x0001U
#endif

static int di_memfd_create(const char *name, unsigned int flags) {
  #ifdef SYS_memfd_create
    return (int)syscall(SYS_memfd_create, name, flags);
  #else
    (void)name;
    (void)flags;
    errno = ENOSYS;

    return -1;
  #endif
}

/* Copy `fd`'s contents into a fresh sealed memfd and return a path the linker
 * can open. `out_fd` keeps the descriptor alive — the caller must hold it for
 * as long as the library is mapped, because /proc/self/fd/N is just a handle
 * to it. On success returns a malloc'd string like "/proc/self/fd/42". */
char *di_anon_lib_path(int source_fd, const char *tag, size_t index, int *out_fd) {
  char name[64];
  snprintf(name, sizeof(name), "diksu-zgx-%s-%zu", tag, index);

  int memfd = di_memfd_create(name, MFD_CLOEXEC);
  if (memfd < 0) {
    LOGE("memfd_create failed for %s: %s", name, strerror(errno));

    return NULL;
  }

  /* Stream the ELF across. Modules are a few hundred KB; a fixed buffer keeps
   * this off the heap and works the same on 32- and 64-bit. */
  char buffer[64 * 1024];
  off_t offset = 0;
  for (;;) {
    ssize_t got = pread(source_fd, buffer, sizeof(buffer), offset);
    if (got == 0) break;

    if (got < 0) {
      if (errno == EINTR) continue;

      LOGE("read module for %s failed: %s", name, strerror(errno));
      close(memfd);

      return NULL;
    }

    ssize_t written = 0;
    while (written < got) {
      ssize_t put = pwrite(memfd, buffer + written, (size_t)(got - written), offset + written);
      if (put < 0) {
        if (errno == EINTR) continue;

        LOGE("write memfd for %s failed: %s", name, strerror(errno));
        close(memfd);

        return NULL;
      }
      written += put;
    }
    offset += got;
  }

  if (offset == 0) {
    LOGE("module for %s is empty", name);
    close(memfd);

    return NULL;
  }

  char *path = NULL;
  if (asprintf(&path, "/proc/self/fd/%d", memfd) < 0) {
    LOGE("asprintf failed for memfd path");
    close(memfd);

    return NULL;
  }

  *out_fd = memfd;

  LOGD("Module %s staged anonymously (%lld bytes)", name, (long long)offset);

  return path;
}
