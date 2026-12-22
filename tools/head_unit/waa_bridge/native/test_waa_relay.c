#include <arpa/inet.h>
#include <assert.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#include "waa_relay_core.h"

#define TEST_BYTES (4 * 1024 * 1024)
#define TEST_PORT 19288

static int g_unix_listen = -1;
static int g_relay_rc = -99;
static char g_peer_ip[64];
static uint8_t *g_echo_recv = NULL;
static int64_t g_unix_rx = 0;

static uint64_t now_ms(void) {
  struct timeval tv;
  gettimeofday(&tv, NULL);
  return (uint64_t)tv.tv_sec * 1000ULL + (uint64_t)(tv.tv_usec / 1000);
}

static void on_accept(const char *peer_ip, void *user) {
  (void)user;
  strncpy(g_peer_ip, peer_ip, sizeof(g_peer_ip) - 1);
}

static void *relay_thread(void *arg) {
  WaaRelayServer *srv = (WaaRelayServer *)arg;
  g_relay_rc = waa_relay_accept_and_pump(srv, on_accept, NULL);
  return NULL;
}

static void *unix_echo_thread(void *arg) {
  (void)arg;
  int fd = accept(g_unix_listen, NULL, NULL);
  assert(fd >= 0);
  uint8_t buf[65536];
  size_t total = 0;
  while (total < TEST_BYTES) {
    ssize_t r = read(fd, buf, sizeof(buf));
    if (r <= 0) break;
    size_t off = 0;
    while (off < (size_t)r) {
      ssize_t w = write(fd, buf + off, (size_t)r - off);
      assert(w > 0);
      off += (size_t)w;
    }
    total += (size_t)r;
  }
  g_unix_rx = (int64_t)total;
  close(fd);
  return NULL;
}

int main(void) {
  const char *sock_path = "/tmp/test_waa_relay.sock";
  unlink(sock_path);

  g_unix_listen = socket(AF_UNIX, SOCK_STREAM, 0);
  assert(g_unix_listen >= 0);
  struct sockaddr_un uaddr;
  memset(&uaddr, 0, sizeof(uaddr));
  uaddr.sun_family = AF_UNIX;
  strncpy(uaddr.sun_path, sock_path, sizeof(uaddr.sun_path) - 1);
  assert(bind(g_unix_listen, (struct sockaddr *)&uaddr, sizeof(uaddr)) == 0);
  assert(listen(g_unix_listen, 1) == 0);

  WaaRelayServer *srv = waa_relay_start("127.0.0.1", TEST_PORT, sock_path);
  assert(srv != NULL);
  assert(waa_relay_is_listening(srv) == 1);

  pthread_t ut, rt;
  assert(pthread_create(&ut, NULL, unix_echo_thread, NULL) == 0);
  assert(pthread_create(&rt, NULL, relay_thread, srv) == 0);

  /* Connect TCP client and pump 4 MB round-trip concurrently. */
  int cfd = socket(AF_INET, SOCK_STREAM, 0);
  assert(cfd >= 0);
  struct sockaddr_in sa;
  memset(&sa, 0, sizeof(sa));
  sa.sin_family = AF_INET;
  sa.sin_port = htons(TEST_PORT);
  inet_pton(AF_INET, "127.0.0.1", &sa.sin_addr);
  assert(connect(cfd, (struct sockaddr *)&sa, sizeof(sa)) == 0);

  uint8_t *tx = (uint8_t *)malloc(TEST_BYTES);
  g_echo_recv = (uint8_t *)malloc(TEST_BYTES);
  assert(tx && g_echo_recv);
  for (size_t i = 0; i < TEST_BYTES; i++) tx[i] = (uint8_t)((i * 131u + 17u) & 0xFFu);

  uint64_t t0 = now_ms();
  size_t sent = 0, got = 0;
  /* Use poll() on cfd to avoid deadlock over 4 MB round-trip. */
  int fl = fcntl(cfd, F_GETFL, 0);
  fcntl(cfd, F_SETFL, fl | O_NONBLOCK);
  while (sent < TEST_BYTES || got < TEST_BYTES) {
    struct pollfd pfd;
    pfd.fd = cfd;
    pfd.events = 0;
    if (sent < TEST_BYTES) pfd.events |= POLLOUT;
    if (got < TEST_BYTES) pfd.events |= POLLIN;
    assert(poll(&pfd, 1, 5000) > 0);
    if ((pfd.revents & POLLOUT) && sent < TEST_BYTES) {
      size_t chunk = TEST_BYTES - sent;
      if (chunk > 65536) chunk = 65536;
      ssize_t w = write(cfd, tx + sent, chunk);
      if (w > 0) sent += (size_t)w;
    }
    if ((pfd.revents & POLLIN) && got < TEST_BYTES) {
      size_t chunk = TEST_BYTES - got;
      if (chunk > 65536) chunk = 65536;
      ssize_t r = read(cfd, g_echo_recv + got, chunk);
      if (r > 0) got += (size_t)r;
    }
  }
  uint64_t elapsed = now_ms() - t0;
  close(cfd);

  pthread_join(ut, NULL);
  pthread_join(rt, NULL);

  assert(g_relay_rc == 1);
  assert(g_unix_rx == TEST_BYTES);
  assert(memcmp(tx, g_echo_recv, TEST_BYTES) == 0);
  assert(strcmp(g_peer_ip, "127.0.0.1") == 0);

  int64_t st[5] = {0};
  waa_relay_get_stats(srv, st);
  assert(st[0] == TEST_BYTES);
  assert(st[1] == TEST_BYTES);
  assert(st[2] == 1);
  assert(st[3] == 0);

  /* Verify stale half-open client 1 is preempted when client 2 connects. */
  assert(pthread_create(&rt, NULL, relay_thread, srv) == 0);
  int c1 = socket(AF_INET, SOCK_STREAM, 0);
  assert(c1 >= 0);
  assert(connect(c1, (struct sockaddr *)&sa, sizeof(sa)) == 0);
  /* Accept c1's unix side and keep both open & idle. */
  int u1 = accept(g_unix_listen, NULL, NULL);
  assert(u1 >= 0);
  /* Second client connects while c1 stays open and silent. */
  uint64_t t_pre = now_ms();
  int c2 = socket(AF_INET, SOCK_STREAM, 0);
  assert(c2 >= 0);
  assert(connect(c2, (struct sockaddr *)&sa, sizeof(sa)) == 0);
  pthread_join(rt, NULL);
  uint64_t pre_ms = now_ms() - t_pre;
  assert(g_relay_rc == 1);
  assert(pre_ms < 200);
  close(u1);
  close(c1);

  /* Now relay must immediately accept c2 and forward a ping-pong byte burst cleanly. */
  assert(pthread_create(&rt, NULL, relay_thread, srv) == 0);
  int u2 = accept(g_unix_listen, NULL, NULL);
  assert(u2 >= 0);
  const char ping[] = "waa-reconnect-ok";
  char pong[32] = {0};
  assert(write(c2, ping, sizeof(ping)) == (ssize_t)sizeof(ping));
  assert(read(u2, pong, sizeof(ping)) == (ssize_t)sizeof(ping));
  assert(memcmp(ping, pong, sizeof(ping)) == 0);
  close(u2);
  close(c2);
  pthread_join(rt, NULL);
  assert(g_relay_rc == 1);
  waa_relay_get_stats(srv, st);
  assert(st[2] == 3);

  /* Verify clean wakeup from idle accept via waa_relay_stop() in < 100 ms. */
  assert(pthread_create(&rt, NULL, relay_thread, srv) == 0);
  usleep(20000);
  uint64_t s0 = now_ms();
  waa_relay_stop(srv);
  pthread_join(rt, NULL);
  uint64_t stop_ms = now_ms() - s0;
  assert(g_relay_rc == 0);
  assert(stop_ms < 100);
  assert(waa_relay_is_listening(srv) == 0);

  waa_relay_destroy(srv);
  close(g_unix_listen);
  unlink(sock_path);
  free(tx);
  free(g_echo_recv);

  printf("test_waa_relay: ALL PASSED (4 MB round-trip %llums, stop wakeup %llums, peer=%s)\n",
         (unsigned long long)elapsed, (unsigned long long)stop_ms, g_peer_ip);
  return 0;
}
