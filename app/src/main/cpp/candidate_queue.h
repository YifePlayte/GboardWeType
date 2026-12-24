#ifndef WETYPE_CANDIDATE_QUEUE_H
#define WETYPE_CANDIDATE_QUEUE_H

#include <stdint.h>
#include <string.h>

#ifdef __cplusplus
extern "C" {
#endif

/* 候选事件队列：引擎异步搜索，一次 B 可能先收到旧输入的候选。每个事件带上
 * 同批 PendingInput.match 拼出的输入串，daemon 只回复与已发送按键一致的那个。 */
#define CAND_QUEUE 32
typedef struct {
    long it, sid;
    uint32_t version;
    int type;
    int known;
    char input[256];
    char internal[512];
} CandEvent;

/* 调用方持有队列锁：满时丢弃最旧事件并返回其 iterator。 */
static inline long cand_queue_push_locked(CandEvent *q, int *qn, const CandEvent *ev) {
    long dropped = 0;
    if (*qn == CAND_QUEUE) {
        dropped = q[0].it;
        memmove(q, q + 1, sizeof q[0] * (CAND_QUEUE - 1));
        (*qn)--;
    }
    q[(*qn)++] = *ev;
    return dropped;
}

/* 调用方持有队列锁：取出全部事件并清空队列，返回实际拷贝条数。 */
static inline int cand_queue_take_all_locked(
    const CandEvent *q, int *qn, CandEvent *out, int cap) {
    int n = *qn;
    if (n > cap) n = cap;
    if (n > 0) memcpy(out, q, sizeof out[0] * (size_t)n);
    *qn = 0;
    return n;
}

#ifdef __cplusplus
}
#endif

#endif /* WETYPE_CANDIDATE_QUEUE_H */
