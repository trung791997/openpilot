#ifndef AAROAD_API17_COMPAT_H
#define AAROAD_API17_COMPAT_H

#ifndef __ASSEMBLER__

/* Android 4.2.2 (API 17) bionic lacks log2/log2f/exp2/exp2f (added API 18) and
 * older clang headers sometimes emit references to __*_chk or stdin/stdout/stderr.
 * Included via -include ONLY when compiling armeabi-v7a targeting MY16ADA. */

#include <math.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

static inline double aaroad_log2(double x) {
  return log(x) * 1.44269504088896340736;
}
static inline float aaroad_log2f(float x) {
  return logf(x) * 1.44269504088896340736f;
}
static inline double aaroad_exp2(double x) {
  return exp(x * 0.69314718055994530942);
}
static inline float aaroad_exp2f(float x) {
  return expf(x * 0.69314718055994530942f);
}

#ifndef log2
#define log2 aaroad_log2
#endif
#ifndef log2f
#define log2f aaroad_log2f
#endif
#ifndef exp2
#define exp2 aaroad_exp2
#endif
#ifndef exp2f
#define exp2f aaroad_exp2f
#endif

#ifdef __cplusplus
}
#endif

#endif /* !__ASSEMBLER__ */

#endif
