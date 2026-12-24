#define _GNU_SOURCE
/* Host-side tests for jinterop.c helpers: line protocol, candidate cache,
 * candidate event queue overflow and iterator release. */
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "jinterop.c"

int gwt_embedded = 0;
int gwt_cmd_fd = 0;
int gwt_out_fd = 1;
void gwt_engine_event(const char *input, int known) { (void)input; (void)known; }
void gwt_cloud_event(void) {}
int gwt_has_glyph(const char *text) { (void)text; return 1; }

static long g_released_count = 0;
static long g_released_last = 0;

static void stub_release(void *env, void *obj, long it) {
    (void)env;
    (void)obj;
    g_released_count++;
    g_released_last = it;
}

static void reset_queue(void) {
    pthread_mutex_lock(&g_cand_mu);
    g_cand_qn = 0;
    pthread_mutex_unlock(&g_cand_mu);
    g_cur_it = 0;
    g_released_count = 0;
    g_released_last = 0;
    g_native_dci = (void *)(uintptr_t)stub_release;
}

static CandEvent make_event(long it) {
    CandEvent ev;
    memset(&ev, 0, sizeof ev);
    ev.it = it;
    ev.sid = 1;
    ev.version = 1;
    ev.type = 0;
    ev.known = 1;
    snprintf(ev.input, sizeof ev.input, "it-%ld", it);
    snprintf(ev.internal, sizeof ev.internal, "it-%ld", it);
    return ev;
}

static void test_line_protocol(void) {
    int fds[2];
    assert(pipe(fds) == 0);
    g_proto_fd = fds[1];
    proto_printf("CAND\t你好\t@P:ni\n");
    close(fds[1]);
    char buf[128];
    memset(buf, 0, sizeof buf);
    ssize_t n = read(fds[0], buf, sizeof buf - 1);
    close(fds[0]);
    assert(n > 0);
    assert(strcmp(buf, "CAND\t你好\t@P:ni\n") == 0);

    char *b = NULL;
    size_t len = 0, cap = 0;
    proto_buf_append(&b, &len, &cap, "A", 1);
    proto_buf_append(&b, &len, &cap, "BC", 2);
    assert(len == 3);
    assert(strcmp(b, "ABC") == 0);
    free(b);
}

static void test_candidate_cache_clear(void) {
    CandCache *c = &g_local_cache;
    memset(c, 0, sizeof *c);
    for (int round = 0; round < 8; round++) {
        int n = round == 0 ? MAX_CAND : 512;
        for (int i = 0; i < n; i++) {
            c->id_buf[i] = malloc(8);
            assert(c->id_buf[i] != NULL);
            memset(c->id_buf[i], i & 0xFF, 8);
            c->id_obj[i].magic = JB_MAGIC;
            c->id_obj[i].data = c->id_buf[i];
            c->id_obj[i].len = 8;
            c->id[i] = &c->id_obj[i];
        }
        c->n = n;
        c->pinyin[0][0] = 'a';
        cache_clear(c);
        assert(c->n == 0);
        assert(c->pinyin[0][0] == 0);
        for (int i = 0; i < n; i++) {
            assert(c->id_buf[i] == NULL);
            assert(c->id[i] == NULL);
            assert(c->id_obj[i].data == NULL);
            assert(c->id_obj[i].len == 0);
        }
    }
    assert(wetype_parse_fuzzy_flags("z_zh,s_sh,n_l") ==
           (WETYPE_FUZZY_Z_ZH | WETYPE_FUZZY_S_SH | WETYPE_FUZZY_N_L));
}

static void test_queue_overflow(void) {
    reset_queue();
    for (long i = 1; i <= CAND_QUEUE + 8; i++) {
        CandEvent ev = make_event(i);
        long dropped = cand_queue_push(&ev);
        long expected = i > CAND_QUEUE ? i - CAND_QUEUE : 0;
        assert(dropped == expected);
    }
    assert(g_cand_qn == CAND_QUEUE);
    assert(g_released_count == 8);
    for (int i = 0; i < CAND_QUEUE; i++) {
        assert(g_cand_q[i].it == i + 9);
        assert(strcmp(g_cand_q[i].input, "") != 0);
    }
    daemon_drop_events((void *)(uintptr_t)stub_release);
    assert(g_cand_qn == 0);
    assert(g_released_count == 8 + CAND_QUEUE);
}

static void test_queue_stress(void) {
    const long total = 200000;
    reset_queue();
    for (long i = 1; i <= total; i++) {
        CandEvent ev = make_event(i);
        long dropped = cand_queue_push(&ev);
        long expected = i > CAND_QUEUE ? i - CAND_QUEUE : 0;
        assert(dropped == expected);
        assert(g_cand_qn <= CAND_QUEUE);
    }
    daemon_drop_events((void *)(uintptr_t)stub_release);
    assert(g_cand_qn == 0);
    assert(g_released_count == total);
}

int main(void) {
    test_line_protocol();
    test_candidate_cache_clear();
    test_queue_overflow();
    test_queue_stress();
    printf("native tests passed: protocol/cache/queue\n");
    return 0;
}
