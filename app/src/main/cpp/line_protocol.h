#ifndef WETYPE_LINE_PROTOCOL_H
#define WETYPE_LINE_PROTOCOL_H

#include <stddef.h>
#include <stdlib.h>
#include <string.h>

#ifdef __cplusplus
extern "C" {
#endif

/* 追加到行协议输出缓冲区；失败时保持原缓冲区不变。 */
static inline void proto_buf_append(char **buf, size_t *len, size_t *cap,
                                    const char *s, size_t n) {
    if (*len + n + 1 > *cap) {
        size_t nc = *cap ? *cap : 4096;
        while (nc < *len + n + 1) nc *= 2;
        char *nb = realloc(*buf, nc);
        if (!nb) return;
        *buf = nb;
        *cap = nc;
    }
    memcpy(*buf + *len, s, n);
    *len += n;
    (*buf)[*len] = 0;
}

#ifdef __cplusplus
}
#endif

#endif /* WETYPE_LINE_PROTOCOL_H */
