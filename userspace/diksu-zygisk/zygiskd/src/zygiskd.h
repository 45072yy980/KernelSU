#ifndef ZYGISKD_H
#define ZYGISKD_H

#include "constants.h"

void zygiskd_start(char *restrict argv[]);

/* DikSU: engine settings, loaded once in main() before the daemon starts
 * answering denylist queries. Defined in zygiskd.c. */
extern struct di_zygisk_config di_config;

#endif /* ZYGISKD_H */
