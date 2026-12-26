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

static void test_command_protocol(void) {
    int fds[2];
    assert(pipe(fds) == 0);
    gwt_embedded = 1;
    gwt_cmd_fd = fds[0];
    g_in_len = 0;

    const char *batch = "B nihao\n";
    assert(write(fds[1], batch, strlen(batch)) == (ssize_t)strlen(batch));
    assert(cmd_next_is_batch() == 1);
    char line[64];
    assert(cmd_read(line, sizeof line, 0) == 1);
    assert(strcmp(line, "B nihao") == 0);

    const char *partial = "PING\nCA";
    assert(write(fds[1], partial, strlen(partial)) == (ssize_t)strlen(partial));
    assert(cmd_read(line, sizeof line, 0) == 1);
    assert(strcmp(line, "PING") == 0);
    assert(cmd_next_is_batch() == 0);
    assert(cmd_read(line, sizeof line, 0) == 0);
    assert(write(fds[1], "ND\n", 3) == 3);
    assert(cmd_read(line, sizeof line, 0) == 1);
    assert(strcmp(line, "CAND") == 0);

    char longline[32];
    memset(longline, 'x', sizeof longline - 1);
    longline[sizeof longline - 1] = '\n';
    assert(write(fds[1], longline, sizeof longline) == (ssize_t)sizeof longline);
    assert(cmd_read(line, 8, 0) == 1);
    assert(strlen(line) == 7);
    assert(strncmp(line, "xxxxxxx", 7) == 0);

    assert(hexv('0') == 0 && hexv('9') == 9 && hexv('a') == 10 &&
           hexv('F') == 15 && hexv('g') == -1);
    char *decoded = hex_to_alloc("4142");
    assert(decoded != NULL && strcmp(decoded, "AB") == 0);
    free(decoded);
    decoded = hex_to_alloc("-");
    assert(decoded != NULL && strcmp(decoded, "") == 0);
    free(decoded);
    assert(hex_to_alloc("123") == NULL);
    assert(hex_to_alloc("zz") == NULL);
    assert(strcmp(t9_group('2'), "abc") == 0);
    assert(strcmp(t9_group('9'), "wxyz") == 0);
    assert(t9_group('1') == NULL);

    assert(wetype_double_pin_solution("0") == 0);
    assert(wetype_double_pin_solution("3") == 3);
    assert(wetype_double_pin_solution("7") == 7);
    assert(wetype_double_pin_solution("8") == 0);
    assert(wetype_double_pin_solution("3x") == 0);
    assert(wetype_double_pin_solution(NULL) == 0);
    memset(&g_aug, 0, sizeof g_aug);
    g_aug.magic = JO_MAGIC;
    g_double_pin_solution = 3;
    apply_double_pin_config();
    assert(obj_int_field(&g_aug, "double_pin_solution", 0) == 3);
    g_double_pin_solution = 9;
    apply_double_pin_config();
    assert(obj_int_field(&g_aug, "double_pin_solution", -1) == 0);

    close(fds[0]);
    close(fds[1]);
    g_in_len = 0;
}

int main(void) {
    test_line_protocol();
    test_candidate_cache_clear();
    test_queue_overflow();
    test_queue_stress();
    test_command_protocol();
    printf("native tests passed: protocol/cache/queue/command\n");
    return 0;
}
