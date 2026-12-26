// SPDX-License-Identifier: GPL-2.0-only
/*
 * DikSU Ultra — CVE-2026-143204 app-domain UMH finishing helper for
 * 6.6.118-android15-8-gf72a02f47f4b-abogki551678766-4k (4K pages).
 *
 * Executed by call_usermodehelper_exec_work as uid 0 with full caps and no
 * app seccomp, inside the permissive window opened by Stage B.  The marker
 * file is written through a MAP_SHARED mapping established while SELinux is
 * still permissive: loading kernelsu.ko restores Enforcing, after which the
 * helper can no longer open/write files in the app data directory.
 *
 * Protocol with uar_61821:
 *   argv[1] = marker path
 *   logs "KSU_HELPER_START pid=...", "LATE_LOAD_BEGIN", "RESULT=KSU_LIVE"
 *   or "RESULT=KSU_NOT_LIVE"/"RESULT=KSUD_MISSING", then "KSU_HELPER_DONE".
 *
 * <marker>.paths (written by UmhRunner before the engine starts) carries:
 *   line 1: absolute path to libksud.so
 *   line 2: Manager package name
 *   line 3: KMI string (e.g. android15-6.6), optional
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#ifndef SYS_reboot
#define SYS_reboot 142
#endif
#ifndef __NR_pidfd_open
#define __NR_pidfd_open 434
#endif
#ifndef __NR_pidfd_getfd
#define __NR_pidfd_getfd 438
#endif
#ifndef __NR_memfd_create
#define __NR_memfd_create 279
#endif

#define DEFAULT_MARKER "/data/local/tmp/uar_marker.txt"
#define DEFAULT_PACKAGE "me.diksu.ultra"
#define DEFAULT_KMI "android15-6.6"
#define MARKER_MAP_SIZE 32768U

struct root_keeper_report {
	long long copied;
	long long errors;
	long long sources;
	long long scan_errors;
};

static int logfd = -1;
static unsigned char *marker_map;
static size_t marker_map_used;

static void logline(const char *fmt, ...)
{
	char buf[2048];
	va_list ap;
	int n;

	va_start(ap, fmt);
	n = vsnprintf(buf, sizeof(buf), fmt, ap);
	va_end(ap);
	if (n < 0)
		return;
	if (n > (int)sizeof(buf) - 1)
		n = (int)sizeof(buf) - 1;
	if (marker_map != NULL) {
		if (marker_map_used + (size_t)n < MARKER_MAP_SIZE) {
			memcpy(marker_map + marker_map_used, buf, (size_t)n);
			marker_map_used += (size_t)n;
			marker_map[marker_map_used] = 0;
		}
	} else if (logfd >= 0) {
		(void)write(logfd, buf, (size_t)n);
		(void)fsync(logfd);
	}
}

static void logblob(const char *buf, size_t n)
{
	size_t room;

	if (marker_map == NULL) {
		if (logfd >= 0)
			(void)write(logfd, buf, n);
		return;
	}
	room = MARKER_MAP_SIZE - 1 > marker_map_used ?
	       MARKER_MAP_SIZE - 1 - marker_map_used : 0;
	if (n > room)
		n = room;
	memcpy(marker_map + marker_map_used, buf, n);
	marker_map_used += n;
	marker_map[marker_map_used] = 0;
}

static void shrink_marker_file(void)
{
	if (logfd >= 0 && marker_map != NULL && marker_map_used > 0)
		(void)ftruncate(logfd, (off_t)marker_map_used);
}

static int read_file(const char *path, char *buf, size_t cap)
{
	int fd = open(path, O_RDONLY | O_CLOEXEC);
	ssize_t n;

	if (fd < 0)
		return -1;
	n = read(fd, buf, cap - 1);
	close(fd);
	if (n < 0)
		return -1;
	buf[n] = 0;
	return (int)n;
}

static void read_val(const char *tag, const char *path)
{
	char b[2048];
	int n = read_file(path, b, sizeof(b));

	if (n < 0) {
		logline("%s=ERR%d\n", tag, errno);
		return;
	}
	while (n > 0 && (b[n - 1] == '\n' || b[n - 1] == '\r'))
		b[--n] = 0;
	if (n > 1000)
		b[1000] = 0;
	logline("%s=%s\n", tag, b);
}

static int write_enforce(const char *value)
{
	int fd = open("/sys/fs/selinux/enforce", O_WRONLY | O_CLOEXEC);
	int err = 0;
	size_t len = strlen(value);

	if (fd < 0)
		return errno;
	if (write(fd, value, len) != (ssize_t)len)
		err = errno ? errno : EIO;
	close(fd);
	return err;
}

static int module_live(char *line, size_t cap, int *readable)
{
	FILE *f = fopen("/proc/modules", "r");
	char l[512];
	int live = 0;

	if (readable != NULL)
		*readable = 0;
	if (line != NULL && cap > 0)
		line[0] = 0;
	if (f == NULL) {
		static int logged_err;
		if (!logged_err) {
			logged_err = 1;
			logline("PROC_MODULES_OPEN_ERR errno=%d\n", errno);
		}
		return 0;
	}
	if (readable != NULL)
		*readable = 1;
	while (fgets(l, sizeof(l), f) != NULL) {
		if (!strncmp(l, "kernelsu ", 9)) {
			if (line != NULL && cap > 0) {
				snprintf(line, cap, "%s", l);
				while (strlen(line) &&
				       (line[strlen(line) - 1] == '\n' ||
					line[strlen(line) - 1] == '\r'))
					line[strlen(line) - 1] = 0;
			}
			if (strstr(l, " Live"))
				live = 1;
			break;
		}
	}
	fclose(f);
	return live;
}

static int ksu_reboot_probe(void)
{
	int fd = -1;

	errno = 0;
	(void)syscall(SYS_reboot, 0xdeadbeefU, 0xcafebabeU, 0U, &fd);
	if (fd >= 0) {
		(void)close(fd);
		return 1;
	}
	return 0;
}

static int probe_module_state(char *line, size_t cap, const char **source,
			      int *proc_readable_out, int *probe_out)
{
	int proc_readable = 0;
	int proc_live = module_live(line, cap, &proc_readable);
	int probe = 0;
	int live = proc_live;
	const char *src = "none";

	if (proc_live) {
		src = "proc_modules";
	} else if (proc_readable) {
		src = (line != NULL && line[0] != 0) ? "ksu_coming" : "none";
	} else {
		probe = ksu_reboot_probe();
		if (probe) {
			live = 1;
			src = "ksu_reboot_probe";
			if (line != NULL && cap > 0)
				snprintf(line, cap, "kernelsu (ksu_reboot_probe)");
		} else {
			src = "denied";
		}
	}
	if (source != NULL)
		*source = src;
	if (proc_readable_out != NULL)
		*proc_readable_out = proc_readable;
	if (probe_out != NULL)
		*probe_out = probe;
	return live;
}

static void root_keeper_ignore_signals(void)
{
	signal(SIGHUP, SIG_IGN);
	signal(SIGINT, SIG_IGN);
	signal(SIGQUIT, SIG_IGN);
	signal(SIGTERM, SIG_IGN);
	signal(SIGALRM, SIG_IGN);
	signal(SIGUSR1, SIG_IGN);
	signal(SIGUSR2, SIG_IGN);
	signal(SIGPIPE, SIG_IGN);
	signal(SIGXCPU, SIG_IGN);
	signal(SIGXFSZ, SIG_IGN);
}

/*
 * Keep a root-owned reference to every hazard fd held by the engine's
 * kfd-hold* keeper processes.  The engine keepers run as the app uid and are
 * killed when ksud late-load force-stops the Manager; this child (uid 0)
 * survives and keeps the sockets from running their destructors.
 */
static void root_keeper_child(int report_fd)
{
	struct root_keeper_report rep;
	struct rlimit lim;
	DIR *proc;
	struct dirent *de;
	int oomfd;

	memset(&rep, 0, sizeof(rep));
	if (getrlimit(RLIMIT_NOFILE, &lim) == 0) {
		struct rlimit high = { 1048576, 1048576 };
		lim.rlim_cur = lim.rlim_max;
		if (setrlimit(RLIMIT_NOFILE, &high) != 0)
			(void)setrlimit(RLIMIT_NOFILE, &lim);
	}
	(void)setsid();
	(void)prctl(PR_SET_PDEATHSIG, 0);
	(void)prctl(PR_SET_NAME, "hb-root-hold", 0, 0, 0);
	root_keeper_ignore_signals();
	oomfd = open("/proc/self/oom_score_adj", O_WRONLY | O_CLOEXEC);
	if (oomfd >= 0) {
		(void)write(oomfd, "-1000\n", 6);
		close(oomfd);
	}
	proc = opendir("/proc");
	if (proc == NULL) {
		rep.scan_errors++;
	} else {
		while ((de = readdir(proc)) != NULL) {
			char *end = NULL;
			long pid = strtol(de->d_name, &end, 10);
			char comm_path[64], comm[64];
			int comm_fd;
			ssize_t comm_n;
			int pidfd;
			char fd_dir_path[96];
			DIR *fd_dir;
			struct dirent *fe;

			if (de->d_name[0] == 0 || end == NULL || *end != 0 ||
			    pid <= 0)
				continue;
			snprintf(comm_path, sizeof(comm_path), "/proc/%ld/comm",
				 pid);
			comm_fd = open(comm_path, O_RDONLY | O_CLOEXEC);
			if (comm_fd < 0)
				continue;
			comm_n = read(comm_fd, comm, sizeof(comm) - 1);
			close(comm_fd);
			if (comm_n <= 0)
				continue;
			comm[comm_n] = 0;
			while (comm_n > 0 &&
			       (comm[comm_n - 1] == '\n' ||
				comm[comm_n - 1] == '\r'))
				comm[--comm_n] = 0;
			if (strncmp(comm, "kfd-hold", 8) != 0)
				continue;
			pidfd = (int)syscall(__NR_pidfd_open, (pid_t)pid, 0);
			if (pidfd < 0) {
				rep.scan_errors++;
				continue;
			}
			rep.sources++;
			snprintf(fd_dir_path, sizeof(fd_dir_path),
				 "/proc/%ld/fd", pid);
			fd_dir = opendir(fd_dir_path);
			if (fd_dir == NULL) {
				rep.scan_errors++;
				close(pidfd);
				continue;
			}
			while ((fe = readdir(fd_dir)) != NULL) {
				char *fend = NULL;
				long fdnum = strtol(fe->d_name, &fend, 10);
				int dupfd;

				if (fe->d_name[0] == 0 || fend == NULL ||
				    *fend != 0 || fdnum < 3)
					continue;
				dupfd = (int)syscall(__NR_pidfd_getfd, pidfd,
						     (unsigned int)fdnum, 0);
				if (dupfd >= 0)
					rep.copied++;
				else
					rep.errors++;
			}
			closedir(fd_dir);
			close(pidfd);
		}
		closedir(proc);
	}
	(void)write(report_fd, &rep, sizeof(rep));
	close(report_fd);
	for (;;)
		(void)pause();
}

static int read_paths(const char *marker, char *ksud, size_t ksud_cap,
		      char *pkg, size_t pkg_cap, char *kmi, size_t kmi_cap)
{
	char ppath[1200], buf[4096];
	char *p = buf;
	char *dst[3] = { ksud, pkg, kmi };
	size_t cap[3] = { ksud_cap, pkg_cap, kmi_cap };
	int line_i, ok = 1;

	ksud[0] = 0;
	pkg[0] = 0;
	kmi[0] = 0;
	if (snprintf(ppath, sizeof(ppath), "%s.paths", marker) >=
	    (int)sizeof(ppath))
		return -1;
	if (read_file(ppath, buf, sizeof(buf)) <= 0)
		return -1;
	for (line_i = 0; line_i < 3; line_i++) {
		char *e = strchr(p, '\n');
		size_t len;

		if (!e)
			break;
		*e = 0;
		if (e > p && e[-1] == '\r')
			e[-1] = 0;
		len = strlen(p);
		if (len >= cap[line_i]) {
			ok = 0;
			break;
		}
		memcpy(dst[line_i], p, len + 1);
		p = e + 1;
	}
	return ok && ksud[0] ? 0 : -1;
}

static int find_ksud_in(const char *dir, const char *pkg, char *out,
			size_t cap)
{
	DIR *d = opendir(dir);
	struct dirent *de;
	int found = 0;

	if (d == NULL)
		return 0;
	while (!found && (de = readdir(d)) != NULL) {
		char p1[1200], p2[1400];
		struct stat st;

		if (de->d_name[0] == '.')
			continue;
		snprintf(p1, sizeof(p1), "%s/%s", dir, de->d_name);
		if (stat(p1, &st) != 0 || !S_ISDIR(st.st_mode))
			continue;
		if (strstr(de->d_name, pkg) != NULL) {
			snprintf(p2, sizeof(p2), "%s/lib/arm64/libksud.so", p1);
			if (stat(p2, &st) == 0 && S_ISREG(st.st_mode)) {
				snprintf(out, cap, "%s", p2);
				found = 1;
				break;
			}
		}
		{
			DIR *d2 = opendir(p1);
			struct dirent *de2;

			if (d2 == NULL)
				continue;
			while ((de2 = readdir(d2)) != NULL) {
				char p3[1600], p4[1800];

				if (de2->d_name[0] == '.')
					continue;
				if (strstr(de2->d_name, pkg) == NULL)
					continue;
				snprintf(p3, sizeof(p3), "%s/%s", p1,
					 de2->d_name);
				snprintf(p4, sizeof(p4),
					 "%s/lib/arm64/libksud.so", p3);
				if (stat(p4, &st) == 0 && S_ISREG(st.st_mode)) {
					snprintf(out, cap, "%s", p4);
					found = 1;
					break;
				}
			}
			closedir(d2);
		}
	}
	closedir(d);
	return found;
}

int main(int argc, char **argv)
{
	const char *marker = argc > 1 ? argv[1] : DEFAULT_MARKER;
	char ksud[1024] = "", pkg[256] = "", kmi[64] = "";
	char mline[512] = "";
	char *cargv[8];
	const char *source = "none";
	int live = 0, live_final = 0;
	int loader_rc = -1;
	int i;

	{
		int nullfd = open("/dev/null", O_RDWR | O_CLOEXEC);

		if (nullfd >= 0) {
			if (fcntl(STDIN_FILENO, F_GETFD) < 0)
				dup2(nullfd, STDIN_FILENO);
			if (fcntl(STDOUT_FILENO, F_GETFD) < 0)
				dup2(nullfd, STDOUT_FILENO);
			if (fcntl(STDERR_FILENO, F_GETFD) < 0)
				dup2(nullfd, STDERR_FILENO);
			if (nullfd > 2)
				close(nullfd);
		}
	}

	logfd = open(marker, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0666);
	if (logfd >= 0 && logfd <= 2) {
		int hi = fcntl(logfd, F_DUPFD_CLOEXEC, 3);

		if (hi >= 0) {
			close(logfd);
			logfd = hi;
		}
	}
	if (logfd >= 0) {
		(void)fchmod(logfd, 0666);
		if (ftruncate(logfd, (off_t)MARKER_MAP_SIZE) == 0) {
			void *mapped = mmap(NULL, MARKER_MAP_SIZE,
					    PROT_READ | PROT_WRITE,
					    MAP_SHARED, logfd, 0);

			if (mapped != MAP_FAILED) {
				memset(mapped, 0, MARKER_MAP_SIZE);
				marker_map = mapped;
				marker_map_used = 0;
			}
		}
	}
	logline("KSU_HELPER_START pid=%d uid=%u euid=%u\n", (int)getpid(),
		(unsigned)getuid(), (unsigned)geteuid());
	read_val("CTX", "/proc/self/attr/current");
	read_val("ENFORCE_BEFORE", "/sys/fs/selinux/enforce");

	if (getuid() != 0 && geteuid() != 0) {
		logline("RESULT=NOT_ROOT uid=%u\n", (unsigned)getuid());
		logline("KSU_HELPER_DONE\n");
		shrink_marker_file();
		if (logfd >= 0)
			close(logfd);
		return 1;
	}

	{
		int pr = 0, pb = 0;

		live = probe_module_state(mline, sizeof(mline), &source, &pr,
					  &pb);
		logline("MODULE_LIVE_BEFORE=%d %s\n", live, mline);
	}

	/* Root keeper first: duplicate kfd-hold* fds before any module load
	 * or SELinux state change can close or block them. */
	{
		int keeper_pipe[2] = { -1, -1 };
		pid_t keeper_child = -1;

		if (pipe(keeper_pipe) == 0) {
			keeper_child = fork();
			if (keeper_child == 0) {
				close(keeper_pipe[0]);
				if (logfd >= 3)
					close(logfd);
				logfd = -1;
				if (marker_map != NULL) {
					(void)munmap(marker_map,
						     MARKER_MAP_SIZE);
					marker_map = NULL;
				}
				root_keeper_child(keeper_pipe[1]);
				_exit(0);
			}
			if (keeper_child > 0) {
				close(keeper_pipe[1]);
				keeper_pipe[1] = -1;
			} else {
				logline("ROOT_KEEPER=fail reason=fork errno=%d\n",
					errno);
			}
		} else {
			logline("ROOT_KEEPER=fail reason=pipe errno=%d\n",
				errno);
		}
		if (keeper_pipe[0] >= 0) {
			struct root_keeper_report rep;
			struct pollfd pfd;
			ssize_t got = -1;

			memset(&rep, 0, sizeof(rep));
			pfd.fd = keeper_pipe[0];
			pfd.events = POLLIN;
			pfd.revents = 0;
			if (poll(&pfd, 1, 8000) > 0)
				got = read(keeper_pipe[0], &rep, sizeof(rep));
			close(keeper_pipe[0]);
			if (got == (ssize_t)sizeof(rep)) {
				logline("ROOT_KEEPER=held held=%lld pids=%lld errors=%lld scan_errors=%lld child_pid=%d\n",
					rep.copied, rep.sources, rep.errors,
					rep.scan_errors, (int)keeper_child);
			} else {
				logline("ROOT_KEEPER=fail read=%zd errno=%d child_pid=%d\n",
					got, errno, (int)keeper_child);
			}
		}
	}

	if (read_paths(marker, ksud, sizeof(ksud), pkg, sizeof(pkg), kmi,
		       sizeof(kmi)) != 0) {
		logline("PATHS_CFG_MISSING marker=%s.paths\n", marker);
	} else {
		logline("PATHS_FROM_CFG=1 ksud=%s pkg=%s kmi=%s\n", ksud, pkg,
			kmi);
	}
	if (pkg[0] == 0) {
		const char *envp = getenv("KSU_PACKAGE");

		if (envp != NULL && envp[0] != 0)
			snprintf(pkg, sizeof(pkg), "%s", envp);
		else
			snprintf(pkg, sizeof(pkg), "%s", DEFAULT_PACKAGE);
	}
	if (kmi[0] == 0)
		snprintf(kmi, sizeof(kmi), "%s", DEFAULT_KMI);
	if (ksud[0] == 0) {
		if (find_ksud_in("/data/app", pkg, ksud, sizeof(ksud)))
			logline("KSUD_FOUND_SCAN=%s\n", ksud);
	}
	logline("KSUD=%s PKG=%s KMI=%s\n", ksud, pkg, kmi);
	if (ksud[0] == 0 || access(ksud, X_OK) != 0) {
		logline("RESULT=KSUD_MISSING ksud=%s errno=%d\n", ksud, errno);
		logline("KSU_HELPER_DONE\n");
		shrink_marker_file();
		if (logfd >= 0)
			close(logfd);
		return 1;
	}

	/* HyperOS-style module blacklist string, if this kernel has one. */
	{
		int bfd = open("/sys/module/kernel/parameters/module_blacklist",
			       O_WRONLY | O_CLOEXEC);

		if (bfd >= 0) {
			ssize_t bw = write(bfd, "0", 1);

			logline("BLACKLIST_WRITE w=%zd errno=%d\n", bw,
				bw < 0 ? errno : 0);
			close(bfd);
		} else {
			logline("BLACKLIST_OPEN_ERR errno=%d\n", errno);
		}
	}
	{
		int ee = write_enforce("0");

		logline("ENFORCE_KEEP_PERMISSIVE err=%d\n", ee);
	}

	if (live) {
		logline("KSU_ALREADY_LIVE skip_loader=1\n");
		loader_rc = 0;
	} else {
		int mfd = (int)syscall(__NR_memfd_create, "umhksudlog", 0U);
		pid_t pid;

		logline("LATE_LOAD_BEGIN ksud=%s pkg=%s kmi=%s\n", ksud, pkg,
			kmi);
		pid = fork();
		if (pid == 0) {
			int j = 0;

			if (mfd >= 0) {
				dup2(mfd, STDOUT_FILENO);
				dup2(mfd, STDERR_FILENO);
				if (mfd > 2)
					close(mfd);
			}
			cargv[j++] = ksud;
			cargv[j++] = "late-load";
			cargv[j++] = "--allow-shell";
			if (kmi[0]) {
				cargv[j++] = "--kmi";
				cargv[j++] = kmi;
			}
			cargv[j++] = "--package-name";
			cargv[j++] = pkg;
			cargv[j] = NULL;
			execv(ksud, cargv);
			dprintf(STDERR_FILENO,
				"KSUD_EXEC_FAIL errno=%d (%s)\n", errno,
				strerror(errno));
			_exit(127);
		}
		if (pid < 0) {
			logline("LOADER_FORK_FAIL errno=%d\n", errno);
			if (mfd >= 0)
				close(mfd);
		} else {
			int status = 0, done = 0, waited_ms = 0;
			char tmp[4096];
			ssize_t r;

			while (waited_ms < 30000) {
				pid_t w = waitpid(pid, &status, WNOHANG);

				if (w == pid) {
					done = 1;
					break;
				}
				if (w < 0) {
					loader_rc = -1;
					break;
				}
				usleep(100000);
				waited_ms += 100;
			}
			if (done) {
				if (WIFEXITED(status)) {
					loader_rc = WEXITSTATUS(status);
					logline("LOADER_EXIT code=%d waited_ms=%d\n",
						loader_rc, waited_ms);
				} else {
					loader_rc = -2;
					logline("LOADER_SIGNAL status=0x%x\n",
						status);
				}
			} else {
				logline("LOADER_TIMEOUT_MS=%d\n", waited_ms);
			}
			if (mfd >= 0) {
				lseek(mfd, 0, SEEK_SET);
				logline("LOADER_LOG_BEGIN\n");
				while ((r = read(mfd, tmp, sizeof(tmp))) > 0)
					logblob(tmp, (size_t)r);
				logline("\nLOADER_LOG_END\n");
				close(mfd);
			}
		}
	}

	for (i = 0; i < 240; i++) {
		const char *src = "none";
		int pr = 0, pb = 0;
		int now = probe_module_state(mline, sizeof(mline), &src, &pr,
					     &pb);

		if (now) {
			live = 1;
			live_final = now;
			break;
		}
		usleep(250000);
	}
	{
		int pr = 0, pb = 0;

		live_final = probe_module_state(mline, sizeof(mline), &source,
						&pr, &pb);
		logline("MODULE_LIVE_AFTER=%d %s\n", live_final, mline);
		logline("MODULE_SOURCE_AFTER=%s proc_readable=%d probe=%d\n",
			source, pr, pb);
	}
	live = live || live_final;
	if (!live) {
		logline("ENFORCE_LEFT_PERMISSIVE_ON_FAIL=1\n");
	} else {
		int e = write_enforce("1");

		logline("ENFORCE_RESTORE err=%d\n", e);
		read_val("ENFORCE_AFTER", "/sys/fs/selinux/enforce");
	}
	logline("RESULT=%s line=%s loader_rc=%d\n",
		live ? "KSU_LIVE" : "KSU_NOT_LIVE", live ? mline : "not-live",
		loader_rc);
	logline("KSU_HELPER_DONE\n");
	shrink_marker_file();
	if (logfd >= 0)
		close(logfd);
	return live ? 0 : 1;
}
