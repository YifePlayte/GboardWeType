#ifndef WETYPE_FAKE_JNI_TYPES_H
#define WETYPE_FAKE_JNI_TYPES_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct { const char *name; char type; /* s,i,l,f,z,o */ char owned; const void *val; } JField;
typedef struct JObj { unsigned long magic; const char *cls; JField f[48]; int n; } JObj;
typedef struct { unsigned long magic; unsigned char *data; long len; } JBytes;
#define JB_MAGIC 0x4a42595445530001UL
#define JO_MAGIC 0x4a4f424a45435401UL
typedef struct { const char *name; char type; const char *sig; } JIDToken;   /* jfieldID/jmethodID */
typedef struct { void **elem; int len; } JArr;

#ifdef __cplusplus
}
#endif

#endif /* WETYPE_FAKE_JNI_TYPES_H */
