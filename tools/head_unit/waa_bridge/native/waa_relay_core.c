#define _GNU_SOURCE
#include "waa_relay_core.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/ip.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#ifndef MSG_NOSIGNAL
#define MSG_NOSIGNAL 0
#endif

#define RELAY_BUF_SIZE (64 * 1024)
#define RELAY_SOCK_BUF (512 * 1024)

struct WaaRelayServer {
  int listen_fd;
  int wake_pipe[2];
  int port;
  char abstract_name[108];

  volatile int running;
  volatile int listening;
  volatile int active;
  volatile int splice_used;
  volatile int splice_disabled;
  volatile int64_t up_bytes;
  volatile int64_t down_bytes;
  volatile int64_t sessions;
};

static int set_nonblock(int fd) {
  int fl = fcntl(fd, F_GETFL, 0);
  if (fl < 0) return -1;
  return fcntl(fd, F_SETFL, fl | O_NONBLOCK);
}

static void tune_tcp(int fd) {
  int one = 1;
  int buf = RELAY_SOCK_BUF;
  int tos = 0xA0; /* DSCP CS5 -> UP 5 -> WMM AC_VI (Video) */
  setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
  setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &buf, sizeof(buf));
  setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &buf, sizeof(buf));
  setsockopt(fd, IPPROTO_IP, IP_TOS, &tos, sizeof(tos));
#ifdef TCP_QUICKACK
  setsockopt(fd, IPPROTO_TCP, TCP_QUICKACK, &one, sizeof(one));
#endif
#ifdef SO_NOSIGPIPE
  setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof(one));
#endif
}

static void tune_unix(int fd) {
  int buf = RELAY_SOCK_BUF;
  setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &buf, sizeof(buf));
  setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &buf, sizeof(buf));
#ifdef SO_NOSIGPIPE
  int one = 1;
  setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof(one));
#endif
}

static int connect_local_target(const char *name) {
  int fd = socket(AF_UNIX, SOCK_STREAM, 0);
  if (fd < 0) return -1;

  struct sockaddr_un addr;
  memset(&addr, 0, sizeof(addr));
  addr.sun_family = AF_UNIX;

  size_t nlen = strlen(name);
#ifdef __linux__
  if (nlen == 0 || nlen >= sizeof(addr.sun_path) - 1) {
    close(fd);
    return -1;
  }
  addr.sun_path[0] = '\0';
  memcpy(addr.sun_path + 1, name, nlen);
  socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + nlen);
#else
  if (nlen == 0 || nlen >= sizeof(addr.sun_path)) {
    close(fd);
    return -1;
  }
  memcpy(addr.sun_path, name, nlen + 1);
  socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + nlen + 1);
#endif

  if (connect(fd, (struct sockaddr *)&addr, alen) != 0) {
    close(fd);
    return -1;
  }
  tune_unix(fd);
  set_nonblock(fd);
  return fd;
}

WaaRelayServer *waa_relay_start(const char *bind_ip, int port, const char *abstract_name) {
  if (!abstract_name || !abstract_name[0] || port <= 0 || port > 65535) return NULL;

  WaaRelayServer *srv = (WaaRelayServer *)calloc(1, sizeof(WaaRelayServer));
  if (!srv) return NULL;
  srv->listen_fd = -1;
  srv->wake_pipe[0] = -1;
  srv->wake_pipe[1] = -1;
  srv->port = port;
  strncpy(srv->abstract_name, abstract_name, sizeof(srv->abstract_name) - 1);

  if (pipe(srv->wake_pipe) != 0) {
    free(srv);
    return NULL;
  }
  set_nonblock(srv->wake_pipe[0]);
  set_nonblock(srv->wake_pipe[1]);

  int fd = socket(AF_INET, SOCK_STREAM, 0);
  if (fd < 0) {
    close(srv->wake_pipe[0]);
    close(srv->wake_pipe[1]);
    free(srv);
    return NULL;
  }
  int one = 1;
  setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
  tune_tcp(fd);

  struct sockaddr_in sa;
  memset(&sa, 0, sizeof(sa));
  sa.sin_family = AF_INET;
  sa.sin_port = htons((uint16_t)port);
  if (!bind_ip || !bind_ip[0] || strcmp(bind_ip, "0.0.0.0") == 0) {
    sa.sin_addr.s_addr = htonl(INADDR_ANY);
  } else {
    if (inet_pton(AF_INET, bind_ip, &sa.sin_addr) != 1) {
      close(fd);
      close(srv->wake_pipe[0]);
      close(srv->wake_pipe[1]);
      free(srv);
      return NULL;
    }
  }

  if (bind(fd, (struct sockaddr *)&sa, sizeof(sa)) != 0 || listen(fd, 4) != 0) {
    close(fd);
    close(srv->wake_pipe[0]);
    close(srv->wake_pipe[1]);
    free(srv);
    return NULL;
  }
  set_nonblock(fd);

  srv->listen_fd = fd;
  srv->running = 1;
  srv->listening = 1;
  return srv;
}

typedef struct {
  int from_fd;
  int to_fd;
  int p[2];        /* splice pipe when enabled */
  size_t p_bytes;  /* bytes currently sitting in splice pipe */
  uint8_t *buf;    /* fallback C buffer */
  size_t off;
  size_t len;
  int eof_in;
  int closed_out;
} DirState;

static int pump_dir_splice(WaaRelayServer *srv, DirState *d, int is_up) {
#ifdef __linux__
  /* Drain any bytes already in pipe to destination first. */
  while (d->p_bytes > 0) {
    ssize_t w = splice(d->p[0], NULL, d->to_fd, NULL, d->p_bytes,
                       SPLICE_F_MOVE | SPLICE_F_NONBLOCK);
    if (w > 0) {
      d->p_bytes -= (size_t)w;
      if (is_up) __sync_fetch_and_add(&srv->up_bytes, (int64_t)w);
      else __sync_fetch_and_add(&srv->down_bytes, (int64_t)w);
    } else if (w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
      return 1;
    } else if (w < 0 && (errno == EINVAL || errno == ENOSYS || errno == EOPNOTSUPP)) {
      return -2; /* disable splice */
    } else {
      return -1;
    }
  }
  if (d->eof_in) {
    if (!d->closed_out) {
      shutdown(d->to_fd, SHUT_WR);
      d->closed_out = 1;
    }
    return 0;
  }
  /* Pull from source socket into kernel pipe. */
  for (int iter = 0; iter < 4; iter++) {
    ssize_t r = splice(d->from_fd, NULL, d->p[1], NULL, RELAY_BUF_SIZE,
                       SPLICE_F_MOVE | SPLICE_F_NONBLOCK);
    if (r > 0) {
      d->p_bytes += (size_t)r;
      srv->splice_used = 1;
      ssize_t w = splice(d->p[0], NULL, d->to_fd, NULL, d->p_bytes,
                         SPLICE_F_MOVE | SPLICE_F_NONBLOCK);
      if (w > 0) {
        d->p_bytes -= (size_t)w;
        if (is_up) __sync_fetch_and_add(&srv->up_bytes, (int64_t)w);
        else __sync_fetch_and_add(&srv->down_bytes, (int64_t)w);
      } else if (w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
        return 1;
      } else if (w < 0 && (errno == EINVAL || errno == ENOSYS || errno == EOPNOTSUPP)) {
        return -2;
      } else {
        return -1;
      }
    } else if (r == 0) {
      d->eof_in = 1;
      if (d->p_bytes == 0 && !d->closed_out) {
        shutdown(d->to_fd, SHUT_WR);
        d->closed_out = 1;
      }
      return 0;
    } else if (errno == EAGAIN || errno == EWOULDBLOCK) {
      return 0;
    } else if (errno == EINVAL || errno == ENOSYS || errno == EOPNOTSUPP) {
      return -2;
    } else {
      return -1;
    }
  }
  return 0;
#else
  (void)srv; (void)d; (void)is_up;
  return -2;
#endif
}

static int pump_dir_buf(WaaRelayServer *srv, DirState *d, int is_up) {
  /* Flush pending buffer first. */
  while (d->off < d->len) {
    ssize_t w = send(d->to_fd, d->buf + d->off, d->len - d->off, MSG_NOSIGNAL);
    if (w > 0) {
      d->off += (size_t)w;
      if (is_up) __sync_fetch_and_add(&srv->up_bytes, (int64_t)w);
      else __sync_fetch_and_add(&srv->down_bytes, (int64_t)w);
    } else if (w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
      return 1;
    } else {
      return -1;
    }
  }
  d->off = 0;
  d->len = 0;

  if (d->eof_in) {
    if (!d->closed_out) {
      shutdown(d->to_fd, SHUT_WR);
      d->closed_out = 1;
    }
    return 0;
  }

  int got_data = 0;
  int rc = 0;
  for (int iter = 0; iter < 4; iter++) {
    ssize_t r = recv(d->from_fd, d->buf, RELAY_BUF_SIZE, 0);
    if (r > 0) {
      got_data = 1;
      d->off = 0;
      d->len = (size_t)r;
      ssize_t w = send(d->to_fd, d->buf, d->len, MSG_NOSIGNAL);
      if (w > 0) {
        d->off += (size_t)w;
        if (is_up) __sync_fetch_and_add(&srv->up_bytes, (int64_t)w);
        else __sync_fetch_and_add(&srv->down_bytes, (int64_t)w);
        if (d->off < d->len) { rc = 1; break; }
        d->off = 0;
        d->len = 0;
      } else if (w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
        rc = 1;
        break;
      } else {
        rc = -1;
        break;
      }
    } else if (r == 0) {
      d->eof_in = 1;
      if (!d->closed_out) {
        shutdown(d->to_fd, SHUT_WR);
        d->closed_out = 1;
      }
      break;
    } else if (errno == EAGAIN || errno == EWOULDBLOCK) {
      break;
    } else {
      rc = -1;
      break;
    }
  }
#ifdef TCP_QUICKACK
  if (is_up && got_data && !d->eof_in && rc >= 0) {
    int one = 1;
    setsockopt(d->from_fd, IPPROTO_TCP, TCP_QUICKACK, &one, sizeof(one));
  }
#else
  (void)got_data;
#endif
  return rc;
}

static void init_dir(DirState *d, int from_fd, int to_fd, uint8_t *buf, int want_splice) {
  memset(d, 0, sizeof(*d));
  d->from_fd = from_fd;
  d->to_fd = to_fd;
  d->p[0] = -1;
  d->p[1] = -1;
  d->buf = buf;
#ifdef __linux__
  if (want_splice && pipe(d->p) == 0) {
    set_nonblock(d->p[0]);
    set_nonblock(d->p[1]);
  }
#else
  (void)want_splice;
#endif
}

static void close_dir_pipes(DirState *d) {
  if (d->p[0] >= 0) { close(d->p[0]); d->p[0] = -1; }
  if (d->p[1] >= 0) { close(d->p[1]); d->p[1] = -1; }
}

static int drain_pipe_to_buf(DirState *d, WaaRelayServer *srv, int is_up) {
  while (d->p_bytes > 0 && d->p[0] >= 0) {
    /* Flush any buffered remainder before reading more from the pipe. */
    while (d->off < d->len) {
      ssize_t w = send(d->to_fd, d->buf + d->off, d->len - d->off, MSG_NOSIGNAL);
      if (w > 0) {
        d->off += (size_t)w;
        if (is_up) __sync_fetch_and_add(&srv->up_bytes, (int64_t)w);
        else __sync_fetch_and_add(&srv->down_bytes, (int64_t)w);
      } else if (w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
        break;
      } else {
        return -1;
      }
    }
    if (d->off < d->len) return 0;
    d->off = 0;
    d->len = 0;
    size_t avail = d->p_bytes < RELAY_BUF_SIZE ? d->p_bytes : RELAY_BUF_SIZE;
    ssize_t r = read(d->p[0], d->buf, avail);
    if (r > 0) {
      d->off = 0;
      d->len = (size_t)r;
      d->p_bytes -= (size_t)r;
    } else if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
      break;
    } else {
      return -1;
    }
  }
  while (d->off < d->len) {
    ssize_t w = send(d->to_fd, d->buf + d->off, d->len - d->off, MSG_NOSIGNAL);
    if (w > 0) {
      d->off += (size_t)w;
      if (is_up) __sync_fetch_and_add(&srv->up_bytes, (int64_t)w);
      else __sync_fetch_and_add(&srv->down_bytes, (int64_t)w);
    } else if (w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
      return 0;
    } else {
      return -1;
    }
  }
  d->off = 0;
  d->len = 0;
  return 0;
}

static void pump_session(WaaRelayServer *srv, int tcp_fd, int unix_fd) {
  uint8_t *up_buf = (uint8_t *)malloc(RELAY_BUF_SIZE);
  uint8_t *down_buf = (uint8_t *)malloc(RELAY_BUF_SIZE);
  if (!up_buf || !down_buf) {
    free(up_buf);
    free(down_buf);
    return;
  }

  int try_splice = 0;
#ifdef __linux__
  try_splice = !srv->splice_disabled;
#endif

  DirState up, down;
  init_dir(&up, tcp_fd, unix_fd, up_buf, try_splice);
  init_dir(&down, unix_fd, tcp_fd, down_buf, try_splice);
  if (up.p[0] < 0 || down.p[0] < 0) {
    try_splice = 0;
    close_dir_pipes(&up);
    close_dir_pipes(&down);
  }

  while (srv->running) {
    int up_pending = try_splice ? (up.p_bytes > 0) : (up.off < up.len);
    int down_pending = try_splice ? (down.p_bytes > 0) : (down.off < down.len);
    if (up.eof_in && down.eof_in && !up_pending && !down_pending) break;

    struct pollfd pfds[4];
    nfds_t nfds = 3;
    pfds[0].fd = tcp_fd;
    pfds[0].events = 0;
    pfds[1].fd = unix_fd;
    pfds[1].events = 0;
    pfds[2].fd = srv->wake_pipe[0];
    pfds[2].events = POLLIN;
    if (srv->listen_fd >= 0) {
      pfds[3].fd = srv->listen_fd;
      pfds[3].events = POLLIN;
      nfds = 4;
    }

    if (!up.eof_in && !up_pending) pfds[0].events |= POLLIN;
    if (down_pending) pfds[0].events |= POLLOUT;
    if (!down.eof_in && !down_pending) pfds[1].events |= POLLIN;
    if (up_pending) pfds[1].events |= POLLOUT;

    int rc = poll(pfds, nfds, 250);
    if (rc < 0) {
      if (errno == EINTR) continue;
      break;
    }
    if (rc == 0) continue;
    if (pfds[2].revents & POLLIN) break;
    if (nfds == 4 && (pfds[3].revents & POLLIN)) break; /* new AA phone reconnecting; drop stale session */

    if (try_splice) {
      if ((pfds[0].revents & (POLLIN | POLLHUP | POLLERR)) || (pfds[1].revents & POLLOUT)) {
        int r = pump_dir_splice(srv, &up, 1);
        if (r == -2) {
          srv->splice_disabled = 1;
          try_splice = 0;
          if (drain_pipe_to_buf(&up, srv, 1) < 0) break;
          if (drain_pipe_to_buf(&down, srv, 0) < 0) break;
          close_dir_pipes(&up);
          close_dir_pipes(&down);
          continue;
        }
        if (r < 0) break;
      }
      if ((pfds[1].revents & (POLLIN | POLLHUP | POLLERR)) || (pfds[0].revents & POLLOUT)) {
        int r = pump_dir_splice(srv, &down, 0);
        if (r == -2) {
          srv->splice_disabled = 1;
          try_splice = 0;
          if (drain_pipe_to_buf(&up, srv, 1) < 0) break;
          if (drain_pipe_to_buf(&down, srv, 0) < 0) break;
          close_dir_pipes(&up);
          close_dir_pipes(&down);
          continue;
        }
        if (r < 0) break;
      }
    } else {
      if ((pfds[0].revents & (POLLIN | POLLHUP | POLLERR)) || (pfds[1].revents & POLLOUT)) {
        if (pump_dir_buf(srv, &up, 1) < 0) break;
      }
      if ((pfds[1].revents & (POLLIN | POLLHUP | POLLERR)) || (pfds[0].revents & POLLOUT)) {
        if (pump_dir_buf(srv, &down, 0) < 0) break;
      }
    }
    if ((pfds[0].revents & POLLERR) || (pfds[1].revents & POLLERR)) break;
  }

  close_dir_pipes(&up);
  close_dir_pipes(&down);
  free(up_buf);
  free(down_buf);
}

int waa_relay_accept_and_pump(WaaRelayServer *srv, WaaRelayAcceptCb on_accept, void *user) {
  if (!srv || !srv->running || srv->listen_fd < 0) return 0;

  while (srv->running && srv->listen_fd >= 0) {
    struct pollfd pfds[2];
    pfds[0].fd = srv->listen_fd;
    pfds[0].events = POLLIN;
    pfds[1].fd = srv->wake_pipe[0];
    pfds[1].events = POLLIN;

    int rc = poll(pfds, 2, 500);
    if (rc < 0) {
      if (errno == EINTR) continue;
      return -1;
    }
    if (rc == 0) continue;
    if ((pfds[1].revents & POLLIN) || !srv->running) return 0;
    if (!(pfds[0].revents & POLLIN)) continue;

    struct sockaddr_in peer;
    socklen_t plen = sizeof(peer);
    int tcp_fd = accept(srv->listen_fd, (struct sockaddr *)&peer, &plen);
    if (tcp_fd < 0) {
      if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) continue;
      return -1;
    }
    tune_tcp(tcp_fd);
    set_nonblock(tcp_fd);

    char ip_buf[64];
    ip_buf[0] = '\0';
    inet_ntop(AF_INET, &peer.sin_addr, ip_buf, sizeof(ip_buf));
    if (on_accept) on_accept(ip_buf, user);

    int unix_fd = connect_local_target(srv->abstract_name);
    if (unix_fd < 0) {
      close(tcp_fd);
      return -1;
    }

    __sync_fetch_and_add(&srv->sessions, 1);
    srv->active = 1;
    pump_session(srv, tcp_fd, unix_fd);
    srv->active = 0;

    close(unix_fd);
    close(tcp_fd);
    return 1;
  }
  return 0;
}

void waa_relay_stop(WaaRelayServer *srv) {
  if (!srv) return;
  srv->running = 0;
  srv->listening = 0;
  if (srv->wake_pipe[1] >= 0) {
    char b = 1;
    ssize_t ignored = write(srv->wake_pipe[1], &b, 1);
    (void)ignored;
  }
  int lfd = __sync_lock_test_and_set(&srv->listen_fd, -1);
  if (lfd >= 0) close(lfd);
}

void waa_relay_get_stats(WaaRelayServer *srv, int64_t out5[5]) {
  if (!out5) return;
  if (!srv) {
    memset(out5, 0, 5 * sizeof(int64_t));
    return;
  }
  out5[0] = __sync_fetch_and_add(&srv->up_bytes, 0);
  out5[1] = __sync_fetch_and_add(&srv->down_bytes, 0);
  out5[2] = __sync_fetch_and_add(&srv->sessions, 0);
  out5[3] = srv->active ? 1 : 0;
  out5[4] = srv->splice_used ? 1 : 0;
}

int waa_relay_is_listening(WaaRelayServer *srv) {
  return (srv && srv->listening) ? 1 : 0;
}

void waa_relay_destroy(WaaRelayServer *srv) {
  if (!srv) return;
  waa_relay_stop(srv);
  if (srv->wake_pipe[0] >= 0) { close(srv->wake_pipe[0]); srv->wake_pipe[0] = -1; }
  if (srv->wake_pipe[1] >= 0) { close(srv->wake_pipe[1]); srv->wake_pipe[1] = -1; }
  free(srv);
}
