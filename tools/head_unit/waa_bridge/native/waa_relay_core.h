#ifndef WAA_RELAY_CORE_H
#define WAA_RELAY_CORE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct WaaRelayServer WaaRelayServer;

typedef void (*WaaRelayAcceptCb)(const char *peer_ip, void *user);

/* Starts TCP listener bound to bind_ip (NULL or "" or "0.0.0.0" = INADDR_ANY) on port,
 * relaying accepted connections to Linux abstract UNIX socket "@<abstract_name>"
 * (on __APPLE__ host unit tests, connects to filesystem path <abstract_name>). */
WaaRelayServer *waa_relay_start(const char *bind_ip, int port, const char *abstract_name);

/* Blocks in poll() until a client connects or waa_relay_stop() is called.
 * Pumps TCP <-> UNIX bidirectionally using splice() (auto-fallback to 64 KB C buffers).
 * Returns: 1 = session completed, 0 = stopped, -1 = transient error. */
int waa_relay_accept_and_pump(WaaRelayServer *srv, WaaRelayAcceptCb on_accept, void *user);

/* Signals waa_relay_accept_and_pump() to wake and exit immediately. Safe from any thread. */
void waa_relay_stop(WaaRelayServer *srv);

/* Copies live stats: [up_bytes, down_bytes, sessions, active, splice_used]. */
void waa_relay_get_stats(WaaRelayServer *srv, int64_t out5[5]);

/* Returns 1 if listening socket is open, 0 otherwise. */
int waa_relay_is_listening(WaaRelayServer *srv);

/* Frees server. Caller MUST ensure waa_relay_accept_and_pump() has returned first. */
void waa_relay_destroy(WaaRelayServer *srv);

#ifdef __cplusplus
}
#endif

#endif
