#ifndef MONITOR_H
#define MONITOR_H

#include <stdbool.h>

void init_monitor();

bool trace_zygote(int pid, bool is_tango);

enum rezygiskd_command {
  START = 1,
  STOP = 2,
  EXIT = 3,

  /* sent from daemon */
  ZYGOTE64_INJECTED = 4,
  ZYGOTE32_INJECTED = 5,
  DAEMON64_SET_INFO = 6,
  DAEMON32_SET_INFO = 7,
  DAEMON64_SET_ERROR_INFO = 8,
  DAEMON32_SET_ERROR_INFO = 9,
  /* DikSU: modules finished loading inside zygote. Payload is two uint32:
   * how many were asked for, how many actually loaded. Without this the
   * monitor cannot tell "injected" from "modules actually work".
   * Sent once per zygote, before it starts forking apps. */
  ZYGOTE64_MODULES_LOADED = 10,
  ZYGOTE32_MODULES_LOADED = 11
};

int send_control_command(enum rezygiskd_command cmd);

#endif /* MONITOR_H */