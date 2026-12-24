#ifndef WETYPE_CANDIDATE_CACHE_H
#define WETYPE_CANDIDATE_CACHE_H

#include <stdlib.h>
#include "fake_jni_types.h"

#ifdef __cplusplus
extern "C" {
#endif

#define MAX_CAND 10000

/* 本地/云端候选分开缓存，最终显示列表按 C0996a.f 的合并语义重建。
 * g_ct/g_cid/... 仍是当前展示列表（选择、回复、BLK 共用）。 */
typedef struct {
    int n;
    char txt[MAX_CAND][256];
    char pinyin[MAX_CAND][256];
    unsigned char *id_buf[MAX_CAND];
    JBytes id_obj[MAX_CAND];
    JBytes *id[MAX_CAND];
    int cover[MAX_CAND];
    int kind[MAX_CAND];
    long long flag[MAX_CAND];
    int most_likely_type[MAX_CAND];
    int origin_kind[MAX_CAND];
    int source[MAX_CAND];
    long long input_scene[MAX_CAND];
    long long cloud_service_version[MAX_CAND];
    int icon_id[MAX_CAND];
    unsigned char has_icon[MAX_CAND];
    int gen_type[MAX_CAND];
    int candidate_type[MAX_CAND];
    unsigned char is_cloud[MAX_CAND];
    unsigned char show_icon[MAX_CAND];
    unsigned char is_consume[MAX_CAND];
} CandCache;

static inline void cache_clear(CandCache *c) {
    if (!c) return;
    int limit = c->n;
    if (limit > MAX_CAND) limit = MAX_CAND;
    for (int i = 0; i < limit; i++) {
        if (c->id_buf[i]) { free(c->id_buf[i]); c->id_buf[i] = NULL; }
        c->id_obj[i].magic = JB_MAGIC;
        c->id_obj[i].data = NULL;
        c->id_obj[i].len = 0;
        c->id[i] = NULL;
    }
    c->n = 0;
    c->pinyin[0][0] = 0;
}

#ifdef __cplusplus
}
#endif

#endif /* WETYPE_CANDIDATE_CACHE_H */
