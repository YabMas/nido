/* nido-keep — the one program that reads or writes a clutch's credentials.
 *
 * It is owned by a user no container of nido's runs as, with that user's setuid bit, and the secrets
 * directory is that user's alone (0700, its files 0400). So whatever else runs in a container that
 * mounts the directory cannot open a credential by any path, a link a Job left included: it can only
 * ask here, by name. The directory is compiled in. Nothing is taken from the environment.
 *
 *   nido-keep get <name>             the credential, on stdout
 *   nido-keep put <name> <bytes>     store what stdin holds, which is that many bytes; whole or not at all
 *   nido-keep forget <name>          remove it
 *   nido-keep list                   the names there are, one a line
 *
 * Exits 0 done · 3 no such credential · 4 refused, for what was asked · 5 could not be read or written.
 * On 4 and 5 stderr says why, never a value.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#ifndef KEEP_DIR
#define KEEP_DIR "/nido/secrets"
#endif
#ifndef KEEP_UID
#define KEEP_UID 970
#endif
#define LIMIT 65536   /* bytes of one credential */
#define WAIT_S 30     /* for the writer before */
#define TMP ".new"    /* no name a caller can give; one writer at a time holds the directory */

enum { ABSENT = 3, REFUSED = 4, FAILED = 5 };

static int say(int code, const char *what, int err) {
  fprintf(stderr, "nido-keep: %s%s%s\n", what, err ? ": " : "", err ? strerror(err) : "");
  return code;
}

static int named(const char *n) {
  size_t len = strlen(n);
  return len > 0 && len <= 128 && n[0] != '.' && n[0] != '-' &&
         strspn(n, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._@+-") == len;
}

/* Up to `max` bytes of `fd` into `buf`, until it ends; -1 where it cannot be read. */
static ssize_t slurp(int fd, char *buf, size_t max) {
  size_t n = 0;
  while (n < max) {
    ssize_t r = read(fd, buf + n, max - n);
    if (r == 0) break;
    if (r < 0) { if (errno == EINTR) continue; return -1; }
    n += (size_t)r;
  }
  return (ssize_t)n;
}

static int spill(int fd, const char *buf, size_t n) {
  while (n > 0) {
    ssize_t w = write(fd, buf, n);
    if (w < 0) { if (errno == EINTR) continue; return -1; }
    buf += w; n -= (size_t)w;
  }
  return 0;
}

static int alone(int dir) {
  struct timespec nap = {0, 20 * 1000 * 1000};
  for (int i = 0; i < WAIT_S * 50; i++) {
    if (flock(dir, LOCK_EX | LOCK_NB) == 0) return 0;
    if (errno != EWOULDBLOCK && errno != EINTR) return -1;
    nanosleep(&nap, NULL);
  }
  errno = EBUSY;
  return -1;
}

static char buf[LIMIT + 1];

static int get(int dir, const char *name) {
  struct stat s;
  int fd = openat(dir, name, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
  if (fd < 0) return errno == ENOENT ? ABSENT : say(FAILED, "the credential could not be opened", errno);
  if (fstat(fd, &s) != 0) return say(FAILED, "the credential could not be read", errno);
  if (!S_ISREG(s.st_mode)) return say(FAILED, "what lies under that name is no file", 0);
  ssize_t n = slurp(fd, buf, sizeof buf);
  if (n < 0) return say(FAILED, "the credential could not be read", errno);
  if (n > LIMIT) return say(FAILED, "what lies under that name is too long for a credential", 0);
  if (spill(1, buf, (size_t)n) != 0) return say(FAILED, "the credential could not be handed over", errno);
  return 0;
}

static int put(int dir, const char *name, const char *bytes) {
  char *end;
  errno = 0;
  long want = strtol(bytes, &end, 10);
  if (errno || *bytes < '0' || *bytes > '9' || *end || want > LIMIT)
    return say(REFUSED, "the length is no number of bytes a credential may have", 0);
  /* read before the directory is held: a caller that stops writing keeps nobody waiting */
  ssize_t n = slurp(0, buf, sizeof buf);
  if (n < 0) return say(FAILED, "the value could not be read", errno);
  if (n != want) return say(REFUSED, "the value is not as long as was said, so it is not whole", 0);
  if (alone(dir) != 0) return say(FAILED, "another credential is still being stored or removed", errno);
  if (unlinkat(dir, TMP, 0) != 0 && errno != ENOENT) return say(FAILED, "what a store cut short left could not be removed", errno);
  int fd = openat(dir, TMP, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0400);
  if (fd < 0) return say(FAILED, "the credential could not be written", errno);
  if (spill(fd, buf, (size_t)n) != 0 || fsync(fd) != 0 || close(fd) != 0 || renameat(dir, TMP, dir, name) != 0) {
    int e = errno;
    unlinkat(dir, TMP, 0);
    return say(FAILED, "the credential could not be written", e);
  }
  if (fsync(dir) != 0) return say(FAILED, "the credential is in place and may not outlive a crash", errno);
  return 0;
}

static int forget(int dir, const char *name) {
  if (alone(dir) != 0) return say(FAILED, "another credential is still being stored or removed", errno);
  if (unlinkat(dir, name, 0) != 0) return errno == ENOENT ? ABSENT : say(FAILED, "the credential could not be removed", errno);
  if (fsync(dir) != 0) return say(FAILED, "the credential is removed and may be back after a crash", errno);
  return 0;
}

static int list(int dir) {
  DIR *d = fdopendir(dir);
  if (!d) return say(FAILED, "the credentials could not be listed", errno);
  for (;;) {
    errno = 0;
    struct dirent *e = readdir(d);
    if (!e) break;
    if (named(e->d_name) && puts(e->d_name) < 0) return say(FAILED, "the names could not be handed over", errno);
  }
  if (errno) return say(FAILED, "the credentials could not be listed", errno);
  return fflush(stdout) == 0 ? 0 : say(FAILED, "the names could not be handed over", errno);
}

int main(int argc, char **argv) {
  struct stat s;
  /* a standard stream that is closed would be the number of the next file opened */
  for (int fd = 0; fd < 3; fd++) if (fcntl(fd, F_GETFD) < 0) return FAILED;
  umask(077);
  const char *verb = argc > 1 ? argv[1] : "";
  int is_get = !strcmp(verb, "get") && argc == 3, is_put = !strcmp(verb, "put") && argc == 4,
      is_forget = !strcmp(verb, "forget") && argc == 3, is_list = !strcmp(verb, "list") && argc == 2;
  if (!(is_get || is_put || is_forget || is_list)) return say(REFUSED, "get <name> | put <name> <bytes> | forget <name> | list", 0);
  if (!is_list && !named(argv[2])) return say(REFUSED, "that is no name of a credential", 0);
  if (geteuid() != KEEP_UID)
    return say(FAILED, "it does not run as its own user, so it reaches no credential: the container was started with no-new-privileges, or the program lost its setuid bit", 0);
  int dir = open(KEEP_DIR, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
  if (dir < 0) return say(FAILED, "the secrets directory " KEEP_DIR " could not be opened", errno);
  if (fstat(dir, &s) != 0 || s.st_uid != KEEP_UID || (s.st_mode & 077))
    return say(FAILED, "the secrets directory " KEEP_DIR " is not its own user's alone: bb nido:runtime:up makes it so", 0);
  return is_get ? get(dir, argv[2]) : is_put ? put(dir, argv[2], argv[3]) : is_forget ? forget(dir, argv[2]) : list(dir);
}
