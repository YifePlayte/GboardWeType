#define _GNU_SOURCE
/* jinterop: 伪造迷你 JNIEnv，直接调用厂商 libwxhld_jni.so 的导出函数
 * initialize(JNIEnv*, jobject, jobject)，让胶水层用真实逻辑填引擎结构体。
 * 设计：
 *  - jobject = JObj{类名, 字段表}，字段值是我们罐头数据（canned）
 *  - jfieldID/jmethodID = 指向 token 结构的指针
 *  - 未实现的 JNIEnv 槽位 = 记日志的 stub（返回 0），跑一轮就知道胶水要什么
 *  - 槽位号由 jni.h（AOSP libnativehelper）的 JNINativeInterface 字段偏移得出，
 *    按函数名挂载，不手写数字
 * 对象回收：真实 Android 上这些对象是 local ref，native 调用返回后由 GC 回收；
 * 这里没有 GC，用「登记 + 宽限期回收」模拟（详见 reg_* 注释），否则每次
 * 按键请求泄漏 ~1-2MB（候选对象 + 回调路径对象），回收与队列测试见 scripts/test_native.sh */
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>
#include <dirent.h>
#include <errno.h>
#include <stdint.h>
#include "pinyin_scheme.h"
#include "fuzzy_pinyin.h"
#include <sys/stat.h>
#include <string.h>
#include <dlfcn.h>
#include <link.h>
#include <stdarg.h>
#include <pthread.h>
#include <poll.h>
#include <stddef.h>
#include "jni.h"
#include "candidate_queue.h"
#include "line_protocol.h"
#include "candidate_cache.h"
#include "jinterop_internal.h"

/* ---------- 词库表：运行时解析 index.json ----------
 * 官方词库元数据（name/type/version/is_cell）来自 APK 的
 * assets/config/beta/index.json。构建期不再生成 dict_table.h，
 * 这样模块可以在运行时导入官方 APK 并解析其中的 index.json。 */
#define MAX_DICTS 128
typedef struct { char name[128]; int type; int version; int is_cell; } DictEntry;
static DictEntry g_dict_table[MAX_DICTS];
static int g_dict_n = 0;

/* 在 [start,end) 内查找 "key"，返回值的起始位置（跳过冒号与空白），找不到返回 NULL。 */
static const char *json_value(const char *start, const char *end, const char *key) {
    size_t klen = strlen(key);
    for (const char *p = start; p + klen + 2 <= end; p++) {
        if (*p != '"' || strncmp(p + 1, key, klen) != 0 || p[1 + klen] != '"')
            continue;
        const char *q = p + 2 + klen;
        while (q < end && (*q == ' ' || *q == '\t' || *q == '\n' || *q == '\r')) q++;
        if (q >= end || *q != ':') continue;
        q++;
        while (q < end && (*q == ' ' || *q == '\t' || *q == '\n' || *q == '\r')) q++;
        return q < end ? q : NULL;
    }
    return NULL;
}

/* 解析 JSON 字符串值到 out，返回字符串起始位置之后的位置；失败返回 NULL。 */
static const char *json_string(const char *v, const char *end, char *out, size_t cap) {
    if (v >= end || *v != '"') return NULL;
    const char *p = v + 1;
    size_t n = 0;
    while (p < end && *p != '"') {
        char c = *p++;
        if (c == '\\' && p < end) c = *p++;
        if (n + 1 < cap) out[n++] = c;
    }
    if (p >= end) return NULL;
    out[n] = 0;
    return p + 1;
}

static int json_int(const char *v, const char *end) {
    if (v >= end) return 0;
    return (int)strtol(v, NULL, 10);
}

static int json_bool(const char *v, const char *end) {
    if (v >= end) return 0;
    return !strncmp(v, "true", 4) ? 1 : (!strncmp(v, "false", 5) ? 0 : (atoi(v) != 0));
}

/* 载入 <dict_dir>/index.json；成功返回条目数，失败返回 0。 */
static int dict_table_load(const char *dict_dir) {
    g_dict_n = 0;
    if (!dict_dir || !*dict_dir) return 0;
    char path[700];
    snprintf(path, sizeof path, "%s/index.json", dict_dir);
    FILE *f = fopen(path, "rb");
    if (!f) { fprintf(stderr, "[dict] cannot open %s errno=%d\n", path, errno); return 0; }
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz <= 0 || sz > (8 << 20)) { fclose(f); return 0; }
    char *buf = malloc((size_t)sz + 1);
    if (!buf) { fclose(f); return 0; }
    size_t rd = fread(buf, 1, (size_t)sz, f);
    fclose(f);
    buf[rd] = 0;
    const char *end = buf + rd;

    /* 顶层数组，逐个对象解析 */
    const char *p = buf;
    while (p < end && *p != '[') p++;
    if (p >= end) { free(buf); return 0; }
    p++;
    while (p < end && g_dict_n < MAX_DICTS) {
        while (p < end && (*p == ' ' || *p == '\t' || *p == '\n' || *p == '\r' || *p == ',')) p++;
        if (p >= end || *p == ']') break;
        if (*p != '{') { p++; continue; }
        /* 匹配对象结束位置（字符串内的花括号跳过） */
        const char *obj = p + 1;
        int depth = 1;
        int in_str = 0;
        const char *q = obj;
        while (q < end && depth > 0) {
            char c = *q;
            if (in_str) {
                if (c == '\\' && q + 1 < end) q++;
                else if (c == '"') in_str = 0;
            } else if (c == '"') {
                in_str = 1;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) break;
            }
            q++;
        }
        if (depth != 0) break;
        DictEntry *d = &g_dict_table[g_dict_n];
        memset(d, 0, sizeof *d);
        const char *v = json_value(obj, q, "name");
        if (!v || !json_string(v, q, d->name, sizeof d->name)) { p = q + 1; continue; }
        v = json_value(obj, q, "type");
        d->type = v ? json_int(v, q) : 0;
        v = json_value(obj, q, "version");
        d->version = v ? json_int(v, q) : 0;
        v = json_value(obj, q, "is_cell");
        d->is_cell = v ? json_bool(v, q) : 0;
        g_dict_n++;
        p = q + 1;
    }
    free(buf);
    fprintf(stderr, "[dict] index.json entries=%d\n", g_dict_n);
    return g_dict_n;
}

/* 两类词库共用筛选规则；cell 词库必须走 add_cell_dict，不能交给 config_dict。 */
static int dict_skipped(const char *name) {
    const char *skip=getenv("WETYPE_SKIP_DICTS");
    if (!skip) return 0;
    if (!strcmp(skip,"ALL")) return 1;
    size_t n=strlen(name);
    for (const char *p=skip; *p;) {
        const char *end=strchr(p,',');
        size_t len=end ? (size_t)(end-p) : strlen(p);
        if (len==n && !strncmp(p,name,n)) return 1;
        if (!end) break;
        p=end+1;
    }
    return 0;
}


int harness_net_login(void *h, const char *device_code);

/* ---------- 假 JNI 对象回收 ----------
 * 此前所有构造出的对象常驻内存（每次按键请求 ~300 个 JObj + id byte[]，
 * 线性泄漏）。真实 Android 上胶水层构造的对象是 local ref，native 调用
 * 返回后即可被 GC 回收。这里用登记表 + 宽限期回收模拟：
 *  1) 所有堆分配（JObj/JArr/JBytes）进登记表，互斥锁保护（引擎回调线程
 *     也会分配）；
 *  2) daemon 线程在安全点（B/S/C 命令开头）回收登记时间早于宽限期的对象；
 *  3) NewGlobalRef 的对象被 pin 住，DeleteGlobalRef 后才可回收（JNI 语义）；
 *  4) daemon 启动前的登记项（InitInfo/DictInfo 等初始化对象）永不回收；
 *  5) daemon_fetch_cands 拷走 text/id 后立即释放本轮 candidate 对象
 *     （candidate_get_n 返回给调用方，引擎不再持有，等同 Android 侧 GC）。
 * 环境变量：WETYPE_GC_MS 宽限期（默认 3000），WETYPE_GC_OFF=1 关闭回收，
 * WETYPE_GC_DEBUG=1 打印回收统计。 */
pthread_mutex_t g_reg_mu = PTHREAD_MUTEX_INITIALIZER;
static REnt *g_reg = NULL;
size_t g_regn = 0, g_regcap = 0;
size_t g_reg_keep_from = 0;   /* daemon 启动时的登记数：之前的永不回收 */
long g_gc_grace_ms = 3000;
int g_gc_off = 0, g_gc_debug = 0;
static unsigned long g_gc_freed = 0;
static unsigned long g_pin_calls = 0;   /* NewGlobalRef 次数（诊断 pin 泄漏） */

long mono_ms(void);   /* 定义在 daemon 区，这里前向声明 */
JBytes *g_last_bytes;  /* 最近创建的 byte[]（String([B) 构造用）；定义提前到回收区 */

void reg_add(void *p, RKind k) {
    if (!p) return;
    pthread_mutex_lock(&g_reg_mu);
    if (g_regn == g_regcap) {
        size_t nc = g_regcap ? g_regcap * 2 : 4096;
        REnt *nr = realloc(g_reg, nc * sizeof(REnt));
        if (!nr) { pthread_mutex_unlock(&g_reg_mu); return; }   /* 登记失败：宁漏勿死 */
        g_reg = nr; g_regcap = nc;
    }
    g_reg[g_regn].p = p; g_reg[g_regn].k = k;
    g_reg[g_regn].t = mono_ms(); g_reg[g_regn].pin = 0;
    g_regn++;
    pthread_mutex_unlock(&g_reg_mu);
}
static long reg_find_locked(void *p) {
    for (size_t i = 0; i < g_regn; i++) if (g_reg[i].p == p) return (long)i;
    return -1;
}
/* GlobalRef 语义：pin 期间不回收 */
void reg_pin(void *p, int delta) {
    if (!p) return;
    if (delta > 0) g_pin_calls += delta;
    pthread_mutex_lock(&g_reg_mu);
    long i = reg_find_locked(p);
    if (i >= 0) {
        g_reg[i].pin += delta;
        if (g_reg[i].pin < 0) g_reg[i].pin = 0;
    }
    pthread_mutex_unlock(&g_reg_mu);
}
/* 释放单个对象（已从登记表移除或不会再次扫到） */
static void reg_free_obj(REnt e) {
    if (e.k == R_JOBJ) {
        JObj *o = e.p;
        for (int i = 0; i < o->n; i++)
            if (o->f[i].type == 's' && o->f[i].owned) free((void *)o->f[i].val);
        free(o);
    } else if (e.k == R_JBYTES) {
        JBytes *b = e.p;
        if (b == g_last_bytes) g_last_bytes = NULL;
        free(b->data); free(b);
    } else {
        JArr *a = e.p;
        free(a->elem); free(a);
    }
}
/* 显式释放（调用方所有权的对象）。pin 住的跳过，交回给宽限期回收。 */
int reg_release(void *p) {
    if (!p) return 0;
    pthread_mutex_lock(&g_reg_mu);
    long i = reg_find_locked(p);
    if (i < 0 || g_reg[i].pin) { pthread_mutex_unlock(&g_reg_mu); return 0; }
    REnt e = g_reg[i];
    g_reg[i] = g_reg[g_regn - 1]; g_regn--;
    pthread_mutex_unlock(&g_reg_mu);
    reg_free_obj(e);
    g_gc_freed++;
    return 1;
}
/* 宽限期回收：只在 daemon 主线程的安全点调用。 */
extern void malloc_trim(size_t) __attribute__((weak));
void reg_sweep(void) {
    if (g_gc_off) return;
    pthread_mutex_lock(&g_reg_mu);
    REnt *dead = malloc((g_regn > g_reg_keep_from ? g_regn - g_reg_keep_from : 1) * sizeof(REnt));
    if (!dead) { pthread_mutex_unlock(&g_reg_mu); return; }
    long now = mono_ms();
    size_t nd = 0, w = g_reg_keep_from;
    size_t pinned = 0;
    for (size_t i = 0; i < g_regn; i++) if (g_reg[i].pin) pinned++;
    for (size_t i = g_reg_keep_from; i < g_regn; i++) {
        REnt e = g_reg[i];
        if (!e.pin && now - e.t >= g_gc_grace_ms) dead[nd++] = e;
        else g_reg[w++] = e;
    }
    size_t live = w;
    g_regn = w;
    pthread_mutex_unlock(&g_reg_mu);
    for (size_t i = 0; i < nd; i++) reg_free_obj(dead[i]);
    free(dead);
    if (nd) {
        g_gc_freed += nd;
        if (g_gc_debug)
            fprintf(stderr, "[gc] freed %zu live %zu pinned %zu total %lu\n", nd, live, pinned, g_gc_freed);
    } else if (g_gc_debug) {
        fprintf(stderr, "[gc] freed 0 live %zu pinned %zu total %lu\n", live, pinned, g_gc_freed);
    }
    if (malloc_trim) malloc_trim(0);   /* glibc: 归还释放页给 OS；bionic 无此符号则跳过 */
}

int g_verbose = 1;

/* ---------- 罐头数据 ---------- */
static JObj g_initinfo;
JObj g_group_info;     /* 原生词库同步的 GroupSyncInfo，SessionConfig 与 group_info_changed 共用 */
static const char *CLS_INITINFO = "com/tencent/wxhld/info/InitInfo";

/* Java byte[] 模拟 */

/* 有界登记表仅用于事后 dump；运行时类型识别通过 JObj 自身 magic 标记。 */
JObj *obj_new(const char *cls) {
    JObj *o = calloc(1, sizeof(JObj));
    if (!o) return o;
    o->magic = JO_MAGIC;
    o->cls = cls;
    reg_add(o, R_JOBJ);
    return o;
}
static void dump_all_objs(void) {
    printf("=== 已构造对象（%zu 个，只列有字段的） ===\n", g_regn);
    for (size_t i = 0; i < g_regn; i++) {
        if (g_reg[i].k != R_JOBJ) continue;
        JObj *o = g_reg[i].p;
        if (!o || o->n == 0) continue;
        printf("[obj %zu] %s:", i, o->cls ? o->cls : "?");
        for (int k = 0; k < o->n; k++) {
            JField *f = &o->f[k];
            if (f->type == 's') printf(" %s=\"%s\"", f->name, (const char *)f->val);
            else if (f->type == 'i' || f->type == 'l' || f->type == 'z') printf(" %s=%ld", f->name, (long)f->val);
            else if (f->type == 'o') printf(" %s=%p", f->name, f->val);
            else if (f->type == 'f') { long b = (long)f->val; float fv; memcpy(&fv, &b, sizeof fv); printf(" %s=%f", f->name, fv); }
        }
        printf("\n");
    }
    fflush(stdout);
}
/* 同名字段已存在则原地替换（真实 JNI 语义：字段只有一个值）。
 * owned='s' 缓冲区归 JObj 所有，替换时释放旧值。 */
void obj_setf(JObj *o, const char *name, char type, const void *val, char owned) {
    if (!o) return;
    for (int i = 0; i < o->n; i++) {
        if (!strcmp(o->f[i].name, name)) {
            if (o->f[i].type == 's' && o->f[i].owned && o->f[i].val != val)
                free((void *)o->f[i].val);
            o->f[i].type = type; o->f[i].val = val; o->f[i].owned = owned;
            return;
        }
    }
    if (o->n >= 48) return;   /* 防越界（保险） */
    o->f[o->n].name = name; o->f[o->n].type = type;
    o->f[o->n].owned = owned; o->f[o->n].val = val; o->n++;
}
void obj_set(JObj *o, const char *name, char type, const void *val) {
    obj_setf(o, name, type, val, 0);
}
long f2bits(float x) { long b = 0; memcpy(&b, &x, sizeof x); return b; }
JField *obj_get(JObj *o, const char *name) {
    for (int i = 0; i < o->n; i++)
        if (!strcmp(o->f[i].name, name)) return &o->f[i];
    return NULL;
}
long long obj_long_field(JObj *o, const char *name, long long def) {
    JField *f = o ? obj_get(o, name) : NULL;
    if (!f) return def;
    if (f->type == 'l' || f->type == 'i' || f->type == 'z')
        return (long long)(intptr_t)f->val;
    return def;
}
int obj_int_field(JObj *o, const char *name, int def) {
    long long v = obj_long_field(o, name, (long long)def);
    return (int)v;
}

/* jstring 直接用 JObj 承载，约定字段名 ".str" */
JObj *str_obj(const char *s) {
    JObj *o = obj_new("java/lang/String");
    obj_set(o, ".str", 's', s);
    return o;
}


/* ---------- JNIEnv 实现 ---------- */
void *stub_default(void) {
    void *lr = __builtin_return_address(0);
    LOG("UNIMPL slot called (lr=%p)\n", lr);
    return 0;
}

/* 对象数组：JObj 伪装，cls="[L..."，元素存字段里（定义已提前到回收区） */


/* ---- 候选文本提取与顺序 dump ---- */
int is_jobj(const void *p);

char g_syll_opts[32][64];   /* 当前输入单元的可选音节（SyllableV2） */
char g_syll_ids[32][160];   /* 对应的 Syllable.id（hex，用于 syllable hint） */
int g_syll_n = 0;
pthread_mutex_t g_syll_mu = PTHREAD_MUTEX_INITIALIZER;
long g_active_sid;   /* 定义在 daemon 区，捕获回调早于它 */
void *g_sym_syl;     /* look_up_syllable_by_word（daemon 启动时解析） */
char g_last_input[128];   /* 最近一次采用的候选事件对应输入 */
static pthread_mutex_t g_input_mu = PTHREAD_MUTEX_INITIALIZER;
void set_last_input(const char *value) {
    pthread_mutex_lock(&g_input_mu);
    snprintf(g_last_input, sizeof g_last_input, "%s", value ? value : "");
    pthread_mutex_unlock(&g_input_mu);
}
void copy_last_input(char *out, size_t cap) {
    if (!out || cap == 0) return;
    pthread_mutex_lock(&g_input_mu);
    snprintf(out, cap, "%s", g_last_input);
    pthread_mutex_unlock(&g_input_mu);
}
const char *g_t9_pattern; /* T9：本次按键数字串（如 "64"） */
const char *t9_group(int digit);
int t9_pattern_matches(const char *pattern, const char *input) {
    if (!pattern || !input) return 0;
    size_t n = strlen(pattern);
    if (strlen(input) != n) return 0;
    for (size_t i = 0; i < n; i++) {
        const char *grp = t9_group((unsigned char)pattern[i]);
        if (!grp || !strchr(grp, input[i])) return 0;
    }
    return 1;
}
int t9_input_matches(const char *input) {
    return t9_pattern_matches(g_t9_pattern, input);
}
char t9_digit_for(char c) {
    if (c >= 'A' && c <= 'Z') c = (char)(c + 32);
    static const char *const groups[8] = {
        "abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz"
    };
    for (int d = 0; d < 8; d++) {
        if (strchr(groups[d], c)) return (char)('2' + d);
    }
    return 0;
}
char g_pending_input[512]; /* PendingInputV2 的完整输入串（顶部拼音） */

const char *cand_text(JObj *c) {
    if (!c) return NULL;
    JField *f = obj_get(c, "text");
    if (!f || !f->val) return NULL;
    if (f->type == 's') return (const char *)f->val;            /* SetObjectField 已解包 */
    if (f->type == 'o') {                                        /* 原始 String 对象 */
        JField *sf = obj_get((JObj *)f->val, ".str");
        return sf ? (const char *)sf->val : NULL;
    }
    return NULL;
}
/* 读取任意字符串字段（SetObjectField 可能已解包，也可能是 String 对象）。 */
static const char *obj_str_field(JObj *o, const char *name) {
    if (!o || !is_jobj(o)) return NULL;
    JField *f = obj_get(o, name);
    if (!f || !f->val) return NULL;
    if (f->type == 's') return (const char *)f->val;
    if (f->type == 'o' && is_jobj(f->val)) {
        JField *sf = obj_get((JObj *)f->val, ".str");
        return sf ? (const char *)sf->val : NULL;
    }
    return NULL;
}
/* 首候选的输入音节串：Candidate.candidateInfos 中
 * CandidateInputSyllableWithCorrections（带 start/end）的 syllable 拼起来。
 * 9 键顶部显示的预测拼音就是它。 */
void cand_pinyin(JObj *c, char *out, size_t cap) {
    if (!out || cap == 0) return;
    out[0] = 0;
    if (!c || !is_jobj(c)) return;
    JField *f = obj_get(c, "candidateInfos");
    if (!f || f->type != 'o' || !f->val || is_jobj(f->val)) return;
    JArr *arr = (JArr *)f->val;
    if (!arr->elem || arr->len <= 0 || arr->len > 64) return;
    size_t n = 0;
    for (int i = 0; i < arr->len; i++) {
        JObj *info = (JObj *)arr->elem[i];
        if (!info || !is_jobj(info)) continue;
        /* CandidateSyllableMark 只有 syllable；带 start/end 的才是输入音节。 */
        if (!obj_get(info, "start") || !obj_get(info, "end")) continue;
        const char *syl = obj_str_field(info, "syllable");
        if (!syl || !*syl) continue;
        size_t l = strlen(syl);
        if (n + l + 2 >= cap) break;
        if (n) out[n++] = ' ';
        memcpy(out + n, syl, l);
        n += l;
    }
    out[n] = 0;
}
/* 从 String 对象取 C 字符串（fake JNI 把 jstring 存成 ".str" 字段）。 */
static const char *jstr_value(JObj *o) {
    if (!o || !is_jobj(o)) return NULL;
    JField *f = obj_get(o, ".str");
    return (f && f->val && f->type == 's') ? (const char *)f->val : NULL;
}
/* look_up_syllable_by_word("你号") -> ["ni","hao"]，拼成 "ni hao"。 */
void word_syllables(const char *word, char *out, size_t cap) {
    if (!out || cap == 0) return;
    out[0] = 0;
    if (!g_sym_syl || !word || !*word) return;
    void *res = ((void *(*)(void *, void *, void *))g_sym_syl)(g_env, NULL, str_obj(word));
    if (!res || is_jobj(res)) return;
    JArr *a = (JArr *)res;
    if (!a->elem || a->len <= 0 || a->len > 32) return;
    size_t n = 0;
    for (int i = 0; i < a->len; i++) {
        const char *s = jstr_value((JObj *)a->elem[i]);
        if (!s || !*s) continue;
        size_t l = strlen(s);
        if (n + l + 2 >= cap) break;
        if (n) out[n++] = ' ';
        memcpy(out + n, s, l);
        n += l;
    }
    out[n] = 0;
    for (size_t i = 0; i < n; i++) if (out[i] == ',') out[i] = ' ';
}
/* PendingInputV2.pendingInputs -> 完整输入串（官方顶部拼音的来源）。 */
static void capture_pending_input(JObj *ev) {
    JField *pf = obj_get(ev, "pendingInputs");
    if (!pf || pf->type != 'o' || !pf->val || is_jobj(pf->val)) return;
    JArr *pa = (JArr *)pf->val;
    if (!pa->elem || pa->len <= 0 || pa->len > 128) return;
    char buf[512];
    size_t n = 0;
    for (long k = 0; k < pa->len && k < 64; k++) {
        JObj *pi = (JObj *)pa->elem[k];
        if (!pi || !is_jobj(pi) || !pi->cls) continue;
        const char *field = NULL;
        if (strstr(pi->cls, "PendingSelectedText")) field = "text";
        else if (strstr(pi->cls, "PendingExactlyMatch")) field = "match";
        else if (strstr(pi->cls, "PendingDeletion")) field = "deleted";
        else if (strstr(pi->cls, "PendingReplacement")) field = "from";
        else if (strstr(pi->cls, "PendingExchange")) field = "left";
        else if (strstr(pi->cls, "PendingSeparator")) field = "text";
        if (!field) continue;
        JField *ff = obj_get(pi, field);
        if (ff && ff->type == 's' && ff->val) {
            const char *str = (const char *)ff->val;
            size_t l = strlen(str);
            if (n + l + 2 < sizeof buf) {
                if (n) buf[n++] = ' ';
                memcpy(buf + n, str, l);
                n += l;
            }
        }
    }
    buf[n] = 0;
    if (n) {
        pthread_mutex_lock(&g_syll_mu);
        snprintf(g_pending_input, sizeof g_pending_input, "%s", buf);
        pthread_mutex_unlock(&g_syll_mu);
    }

}

/* 从 onBatchEvent 的 BatchEmitEvent[] 中取 SyllableV2.syllables：
 * 这是当前输入单元的可选音节（9 键左侧列）。 */
void capture_syllables(long sid, void *events) {
    JArr *arr = (JArr *)events;
    if (!arr || !arr->elem || arr->len <= 0 || arr->len > 256) return;
    for (int i = 0; i < arr->len; i++) {
        JObj *ev = (JObj *)arr->elem[i];
        if (!ev || !is_jobj(ev) || !ev->cls) continue;
        if (strstr(ev->cls, "PendingInputV2")) {
            if (!(g_active_sid && sid && sid != g_active_sid)) capture_pending_input(ev);
            continue;
        }
        if (!strstr(ev->cls, "SyllableV2")) continue;
        if (g_active_sid && sid && sid != g_active_sid) continue;
        JField *f = obj_get(ev, "syllables");
        if (!f || f->type != 'o' || !f->val || is_jobj(f->val)) continue;
        JArr *syl = (JArr *)f->val;
        if (!syl->elem || syl->len < 0 || syl->len > 64) continue;
        pthread_mutex_lock(&g_syll_mu);
        g_syll_n = 0;
        for (int k = 0; k < syl->len && g_syll_n < 32; k++) {
            JObj *one = (JObj *)syl->elem[k];
            const char *s = obj_str_field(one, "syllable");
            if (!s || !*s) continue;
            snprintf(g_syll_opts[g_syll_n], sizeof g_syll_opts[0], "%s", s);
            g_syll_ids[g_syll_n][0] = 0;
            JField *idf = one ? obj_get(one, "id") : NULL;
            JBytes *jb = (idf && idf->type == 'o' && idf->val &&
                          ((JBytes *)idf->val)->magic == JB_MAGIC) ? (JBytes *)idf->val : NULL;
            if (jb && jb->len > 0 && jb->len <= 64) {
                size_t w = 0;
                for (long b = 0; b < jb->len && w + 2 < sizeof g_syll_ids[0]; b++)
                    w += snprintf(g_syll_ids[g_syll_n] + w, sizeof g_syll_ids[0] - w,
                                  "%02x", jb->data[b]);
            }
            g_syll_n++;
        }
        pthread_mutex_unlock(&g_syll_mu);
    }
}
void clear_syllables(void) {
    pthread_mutex_lock(&g_syll_mu);
    g_syll_n = 0;
    pthread_mutex_unlock(&g_syll_mu);
}
static void dump_order(void *env, void *cg, long it, int n, const char *tag) {
    if (!cg || !it) { printf("[%s] 无 iterator\n", tag); return; }
    JArr *a = (JArr *)((void *(*)(void *, void *, long, int))cg)(env, NULL, it, n);
    if (!a) { printf("[%s] candidate_get_n -> NULL\n", tag); return; }
    for (int i = 0; i < a->len; i++) {
        const char *t = cand_text((JObj *)a->elem[i]);
        printf("[%s] rank%d = %s\n", tag, i, t ? t : "?");
    }
    fflush(stdout);
}
char *g_clsreg[2048]; int g_clsrn;
const char *cls_name(void *jclass) {
    if (!jclass) return "?";
    if (!jclass) return "?";
    {   /* 调试：打印原始 token 与其首字 */
        static int dbg = -1;
        if (dbg < 0) { const char *e = getenv("WETYPE_CLSDBG"); dbg = e ? atoi(e) : 0; }
        if (dbg && dbg < 40) {
            dbg++;
            { const char *s = *(const char **)jclass;
              char tmp[64]; int k;
              for (k = 0; k < 40 && s && s[k]; k++) tmp[k] = (s[k] >= 32 && s[k] < 127) ? s[k] : '?';
              tmp[k] = 0;
              LOG("cls_name(%p) -> %p \"%s\" [reg=%p regn=%d diff=%ld]\n", jclass, (void *)s, tmp,
                  (void *)&g_clsreg[0], g_clsrn, (long)((char *)jclass - (char *)&g_clsreg[0])); }
        }
    }
    return *(const char **)jclass;
}

/* ---------- --daemon 行协议状态 ---------- */
int g_daemon_mode = 0;
int g_proto_fd = 1;             /* 协议输出 fd（原 stdout） */
/* Set by jni_bridge.c when the harness runs inside the app process. */
extern int gwt_embedded;
extern int gwt_cmd_fd;
extern int gwt_out_fd;
extern void gwt_engine_event(const char *input, int known);
extern void gwt_cloud_event(void);
extern int gwt_has_glyph(const char *text);
pthread_mutex_t g_cand_mu = PTHREAD_MUTEX_INITIALIZER;
pthread_cond_t g_cand_cv = PTHREAD_COND_INITIALIZER;
unsigned long g_cand_callback_count = 0;
long g_active_sid;
uint32_t g_native_version;
void *g_native_dci;
__thread JObj *g_local_obj;
/* CloudEngineResult 的字段设置与回调可能跨线程，必须全局保存。 */
JObj *g_cloud_obj;
__thread long g_callback_sid;
static uint32_t event_version(JObj *obj) {
    JField *f=obj ? obj_get(obj,"version") : NULL;
    return f ? (uint32_t)(uintptr_t)f->val : 0;
}
void release_event(long it) {
    if(it && g_native_dci)((void (*)(void *,void *,long))g_native_dci)(g_env,NULL,it);
}

CandEvent g_cand_q[CAND_QUEUE];
int g_cand_qn = 0;

/* 线程安全入队；丢弃的 iterator 在锁外归还引擎。 */
static long cand_queue_push(const CandEvent *ev) {
    pthread_mutex_lock(&g_cand_mu);
    long dropped = cand_queue_push_locked(g_cand_q, &g_cand_qn, ev);
    pthread_mutex_unlock(&g_cand_mu);
    if (dropped) release_event(dropped);
    return dropped;
}
/* 云端联想结果队列（onCloudEngineResult 的 iterator）。
 * 候选事件队列只收本地 CandidateList；云端 MostLikely 结果单独按 session 保存，
 * 由 A（联想）或 CA（晚到云联想）命令读取并归还 iterator。 */
CloudEvent g_cloud_q[CLOUD_QUEUE];
int g_cloud_qn = 0;
/* PendingInputV2.pendingInputs 的完整可见文本（含 PendingSelectedText 的
 * 分隔符 `'` 等非字母字符；官方客户端 e1.h 用同样字段拼组合串）。
 * 其中字母子序列用于精确匹配已送按键，完整文本用于把候选的
 * cover_input_len（引擎内部字符坐标）换算成用户实际字母数。 */
__thread char g_pi_acc[512];           /* 当前批 PendingInput 可见文本累积 */
__thread char g_pi_cov[512];           /* 参与 cover 坐标的文本（不含已转换中文段） */
__thread char g_pi_vis[512];           /* 最近一次完整 cover 坐标文本 */
__thread char g_pi_last[256];          /* 最近一次完整可见文本的字母序列 */
__thread int g_pi_have = 0;
__thread long g_pend_it = 0;           /* 已写入 newIterator、尚未回调的候选 */
__thread int g_pend_known = 0;
__thread char g_pend_input[256];
__thread char g_pend_internal[512];
char g_fetch_internal[512];            /* 本次 fetch 对应候选事件的内部输入串 */
void proto_printf(const char *fmt, ...) {
    va_list ap, ap2;
    va_start(ap, fmt);
    va_copy(ap2, ap);
    int need = vsnprintf(NULL, 0, fmt, ap);
    va_end(ap);
    if (need <= 0) { va_end(ap2); return; }
    char *b = malloc((size_t)need + 1);
    if (!b) { va_end(ap2); return; }
    vsnprintf(b, (size_t)need + 1, fmt, ap2);
    va_end(ap2);
    ssize_t _w = write(g_proto_fd, b, (size_t)need);
    if (_w < 0) { int e = errno; fprintf(stderr, "[proto] write FAIL fd=%d errno=%d\n", g_proto_fd, e); }
    free(b);
}

/* 字符串以 UTF-8 字节的十六进制输出，避免空格/制表符/换行破坏行协议。 */
char *hex_dup(const char *s) {
    static const char hex[] = "0123456789abcdef";
    if (!s) s = "";
    size_t n = strlen(s);
    char *out = malloc(n * 2 + 1);
    if (!out) return NULL;
    for (size_t i = 0; i < n; i++) {
        unsigned char c = (unsigned char)s[i];
        out[i * 2] = hex[c >> 4];
        out[i * 2 + 1] = hex[c & 15];
    }
    out[n * 2] = 0;
    return out;
}

/* 引擎候选回调：只记录计数，不输出候选文本或内部指针。 */
long probe_listener(long a0, long a1, long a2, long a3) {
    if (g_daemon_mode) {   /* 通知 daemon：新候选事件到达 */
        char notify_input[256] = "";
        int notify_known = 0, notify = 0;
        long dropped = 0;
        pthread_mutex_lock(&g_cand_mu);
        unsigned long callback = ++g_cand_callback_count;
        long it = g_pend_it;
        int known = g_pend_known;
        int input_len = known ? (int)strlen(g_pend_input) : -1;
        if (it) {
            CandEvent ev;
            memset(&ev, 0, sizeof ev);
            ev.it = it;
            ev.sid = g_callback_sid;
            ev.version = event_version(g_local_obj);
            ev.type = obj_int_field(g_local_obj, "type", 0);
            ev.known = known;
            snprintf(ev.input, sizeof ev.input, "%s", g_pend_input);
            snprintf(ev.internal, sizeof ev.internal, "%s", g_pend_internal);
            /* daemon 长时间未取：丢最旧并归还 iterator */
            dropped = cand_queue_push_locked(g_cand_q, &g_cand_qn, &ev);
            notify = 1;
            notify_known = known;
            snprintf(notify_input, sizeof notify_input, "%s", g_pend_input);
            g_pend_it = 0;
        }
        pthread_cond_broadcast(&g_cand_cv);
        pthread_mutex_unlock(&g_cand_mu);
        if (dropped) {
            release_event(dropped);
            fprintf(stderr, "[engine] candidate queue full, dropped oldest iterator\n");
        }
        void (*ready)(const char *)=dlsym(RTLD_DEFAULT,"wetype_cloud_ready");
        if(ready && known)ready(g_pend_input);
        fprintf(stderr, "[engine] candidate callback #%lu input_len=%d known=%d\n",
                callback, input_len, known);
        /* 事件推送：通知宿主进程内的 Java 层（不阻塞引擎线程；Java 侧只投递任务）。 */
        if (notify && gwt_embedded) gwt_engine_event(notify_input, notify_known);
    }
    return 0;
}


JObj g_sesscfg;   /* daemon 重建会话复用 */
JObj g_tac;       /* 最近一次 TextAroundCursor（会话重建后重放） */
int g_tac_valid, g_tac_reason;
char g_app_name[256]; /* SessionConfig.app_name 持久缓冲 */
char g_place_holder[256]; /* SessionConfig.text_place_holder 持久缓冲 */
/* EditorInfo.inputType (mirrors N.a.E1 / N.M0): true on TYPE_CLASS_NUMBER(2),
 * TYPE_CLASS_PHONE(3) or TYPE_CLASS_DATETIME(4) fields. */
int g_input_type = 0;
int g_numeric_keyboard = 0;
/* Host UI state (HOST command) mirroring WeType g2/分页 predicates. */
int g_host_custom_phrase = 0;   /* t.a.u(): custom phrase edit active */
int g_host_request_ai = 0;      /* ai.h.a.x(): request AI active */
int g_host_custom_emoji = 0;    /* customemoji.b.a.y(): custom emoji active */
int g_host_alt_kb = 0;          /* N.C1(t.r): alternative words keyboard */
int g_host_hardware_kb = 0;     /* hardware.i.b(): hardware keyboard connected */
int g_host_large_screen = 0;    /* l1.V1(): LARGE layout (landscape/unfoldable) */
int g_keyboard_type = 0;        /* SessionConfig.keyboard_type: 0 pinyin/QWERTY, 1 T9 */
int g_double_pin_solution = 0;  /* SessionConfig.InputAugmenter.double_pin_solution */
/* 嵌套配置对象：结构与默认值取自官方 APK 的 com/tencent/wxhld/info/SessionConfig。
 * 真实 app 由 Java 构造函数填好默认值；这里若缺失，胶水层 auto-complete 会给全 0
 * 的空对象——其中 InputAugmenter 的 enable_exchange（相邻字母乱序纠错）等五个
 * 纠错开关默认应为 true，全 0 会导致引擎关闭全部纠错（乱序输入无法纠错）。 */
static JObj g_wubicfg, g_aug, g_lml, g_lpi, g_cml, g_cpi, g_crec, g_ctr, g_crd, g_cec, g_gsi;
int g_plus_mode = 1, g_smart_spelling = 1, g_spelling_correct = 1, g_emoji = 1, g_kaomoji = 1;
uint32_t g_fuzzy_flags = 0;
int g_english_autocorrect = 1, g_association = 1;
static void build_sesscfg_nested(void) {
    /* WubiConfig：Java 默认值 + i0.j5() 实际设置（enable_comment 默认 true，
     * enable_pinyin/emit_unique_candidate/wildcard_comment 在 j5 中置 true）。 */
    memset(&g_wubicfg, 0, sizeof g_wubicfg);
    g_wubicfg.cls = "com/tencent/wxhld/info/SessionConfig$WubiConfig";
    obj_set(&g_wubicfg, "enable_pinyin", 'z', (void *)1);
    obj_set(&g_wubicfg, "emit_unique_candidate", 'z', (void *)1);
    obj_set(&g_wubicfg, "wildcard_comment", 'z', (void *)1);
    obj_set(&g_wubicfg, "enable_comment", 'z', (void *)1);
    /* InputAugmenter{ exchange/keyboard_neighbour/insert_at_middle/skip=true（Java 默认，
     * app 的 ime_fault_* 设置默认 true 时不再覆盖），shift_key=false（app 的 h5() 总是显式置 false），
     * 模糊音对全 false, double_pin_solution=0(DISABLED) } —— enable_exchange 即乱序纠错 */
    memset(&g_aug, 0, sizeof g_aug);
    g_aug.cls = "com/tencent/wxhld/info/SessionConfig$InputAugmenter";
    obj_set(&g_aug, "wubi_config", 'o', &g_wubicfg);
    /* app 侧 h5() 显式置 false（Java 类默认 true，但总会被覆盖） */
    obj_set(&g_aug, "enable_shift_key_correction", 'z', (void *)0);
    obj_set(&g_aug, "enable_exchange", 'z', (void *)1);
    obj_set(&g_aug, "enable_keyboard_neighbour", 'z', (void *)1);
    obj_set(&g_aug, "enable_insert_at_middle", 'z', (void *)1);
    obj_set(&g_aug, "enable_skip", 'z', (void *)1);
    g_double_pin_solution = wetype_double_pin_solution(getenv("WETYPE_DOUBLE_PIN"));
    obj_set(&g_aug, "double_pin_solution", 'i', (void *)(long)g_double_pin_solution);
    g_fuzzy_flags = wetype_parse_fuzzy_flags(getenv("WETYPE_FUZZY"));
    for (size_t i = 0; i < WETYPE_FUZZY_PAIRS_COUNT; i++) {
        if (g_fuzzy_flags & WETYPE_FUZZY_PAIRS[i].flag) {
            obj_set(&g_aug, WETYPE_FUZZY_PAIRS[i].field, 'z', (void *)1);
        }
    }
    /* LocalMostLikelyConfig{ emoji/text 相关 true } */
    memset(&g_lml, 0, sizeof g_lml);
    g_lml.cls = "com/tencent/wxhld/info/SessionConfig$LocalMostLikelyConfig";
    obj_set(&g_lml, "enable_normal_emoji", 'z', (void *)1);
    obj_set(&g_lml, "enable_kao_emoji", 'z', (void *)1);
    obj_set(&g_lml, "enable_normal_text", 'z', (void *)1);
    obj_set(&g_lml, "enable_easter_egg", 'z', (void *)1);
    obj_set(&g_lml, "enable_easter_egg_sent_out_candidate", 'z', (void *)1);
    obj_set(&g_lml, "enable_most_likely_filter", 'z', (void *)1);
    /* LocalProcessInputConfig{ emoji_in_user_dict/symbol_emoji 等 true } */
    memset(&g_lpi, 0, sizeof g_lpi);
    g_lpi.cls = "com/tencent/wxhld/info/SessionConfig$LocalProcessInputConfig";
    obj_set(&g_lpi, "enable_normal_emoji", 'z', (void *)1);
    obj_set(&g_lpi, "enable_kao_emoji", 'z', (void *)1);
    obj_set(&g_lpi, "enable_emoji_in_user_dict", 'z', (void *)1);
    obj_set(&g_lpi, "enable_symbol_emoji", 'z', (void *)1);
    /* CloudEngineConfig 及其嵌套：默认不开云查询，由 CLOUD 命令开启 */
    memset(&g_cml, 0, sizeof g_cml);
    g_cml.cls = "com/tencent/wxhld/info/SessionConfig$CloudMostLikelyConfig";
    obj_set(&g_cml, "enable_normal_emoji", 'z', (void *)1);
    obj_set(&g_cml, "enable_kao_emoji", 'z', (void *)1);
    obj_set(&g_cml, "enable_baike", 'z', (void *)1);
    obj_set(&g_cml, "enable_normal_text", 'z', (void *)1);
    obj_set(&g_cml, "enable_easter_egg", 'z', (void *)1);
    memset(&g_cpi, 0, sizeof g_cpi);
    g_cpi.cls = "com/tencent/wxhld/info/SessionConfig$CloudProcessInputConfig";
    obj_set(&g_cpi, "return_cnt", 'i', (void *)3);
    obj_set(&g_cpi, "predict_next_n", 'i', (void *)1); /* Y0.z() default true */
    obj_set(&g_cpi, "search_min_interval", 'i', (void *)0); /* feature.a.y() default 0 */
    memset(&g_crec, 0, sizeof g_crec);
    g_crec.cls = "com/tencent/wxhld/info/SessionConfig$CloudRecommendConfig";
    memset(&g_ctr, 0, sizeof g_ctr);
    g_ctr.cls = "com/tencent/wxhld/info/SessionConfig$CloudTextRewriteConfig";
    memset(&g_crd, 0, sizeof g_crd);
    g_crd.cls = "com/tencent/wxhld/info/SessionConfig$CloudResourceDisplayConfig";
    memset(&g_cec, 0, sizeof g_cec);
    g_cec.cls = "com/tencent/wxhld/info/SessionConfig$CloudEngineConfig";
    obj_set(&g_cec, "enable_cloud_search_by_input", 'z', (void *)0);
    obj_set(&g_cec, "enable_cloud_most_likely", 'z', (void *)0);
    obj_set(&g_cec, "most_likely_config", 'o', &g_cml);
    obj_set(&g_cec, "process_input_config", 'o', &g_cpi);
    obj_set(&g_cec, "recommend_config", 'o', &g_crec);
    obj_set(&g_cec, "text_rewrite_config", 'o', &g_ctr);
    obj_set(&g_cec, "resource_display_config", 'o', &g_crd);
    /* GroupSyncInfo：群词库同步信息，引擎只读数值字段，默认全 0 */
    memset(&g_gsi, 0, sizeof g_gsi);
    g_gsi.cls = "com/tencent/wxhld/info/SessionConfig$GroupSyncInfo";
}

long g_group_id = 0, g_group_fs = 0, g_group_hv = 0;
int g_group_seen = 0;

/* i0.Z4：GroupSyncInfo.func_switch 在 Plus 关闭时强制为 0。 */
void apply_group_sync_config(void) {
    obj_set(&g_gsi, "info_unknown", 'z', (void *)(long)(g_group_seen && g_group_id <= 0));
    obj_set(&g_gsi, "fast_sync_for_debug", 'z', (void *)0);
    obj_set(&g_gsi, "group_id", 'l', (void *)(long)g_group_id);
    obj_set(&g_gsi, "func_switch", 'l',
            (void *)(long)((g_group_id > 0 && g_plus_mode) ? g_group_fs : 0));
    obj_set(&g_gsi, "hot_word_current_ver", 'l', (void *)(long)g_group_hv);
    obj_set(&g_sesscfg, "group_sync_info", 'o', &g_gsi);
}

/* i0.N.M0 / N.F1：数字、电话、日期时间以及邮箱/密码类输入视为特殊键盘输入，
 * 此时 i0.N2 不启用云搜索、云候选、云纠错与输入后联想。 */
int is_special_keyboard_input(void) {
    int cls = g_input_type & 0xF;
    if (cls == 2 || cls == 3 || cls == 4) return 1;
    int variation = g_input_type & 0xFFF;
    return variation == 33 || variation == 129 || variation == 145 ||
           variation == 209 || variation == 225;
}

/* i0.N2 顶层派生字段：enable_user_hot_area_record = P2(currentKeyboard)，
 * safe_mode = !report.E.k0()（release 下等价于 !plus）。 */
void apply_session_host_flags(void) {
    int hot_area = !g_host_large_screen && !g_host_hardware_kb &&
                   (g_keyboard_type == 0 || g_keyboard_type == 1);
    obj_set(&g_sesscfg, "enable_user_hot_area_record", 'z', (void *)(long)hot_area);
    obj_set(&g_sesscfg, "safe_mode", 'z', (void *)(long)(!g_plus_mode));
}

/* 拼音 Plus 配置：对齐微信 i0.N2 / P4 / R4 / S4。
 * 拼写 Plus 开启时：云输入/云候选/云纠错按子开关启用，本地纠错关闭；
 * 关闭时：云功能关闭，本地纠错由「拼写检查」控制。键盘邻位纠错保持官方默认开启。 */
void apply_plus_config(void) {
    int on = g_plus_mode;
    int special = is_special_keyboard_input();
    obj_set(&g_cec, "enable_cloud_search_by_input", 'z',
            (void *)(long)(on && g_smart_spelling && !special));
    obj_set(&g_cec, "enable_cloud_most_likely", 'z',
            (void *)(long)(on && (g_smart_spelling || g_emoji || g_kaomoji) && !special));
    obj_set(&g_cec, "enable_cloud_correction", 'z',
            (void *)(long)(on && g_spelling_correct && !special));
    obj_set(&g_sesscfg, "enable_local_correction", 'z',
            (void *)(long)(!on && g_spelling_correct));
    obj_set(&g_aug, "enable_keyboard_neighbour", 'z', (void *)1);
    obj_set(&g_lml, "enable_normal_emoji", 'z', (void *)(long)g_emoji);
    obj_set(&g_lpi, "enable_normal_emoji", 'z', (void *)(long)g_emoji);
    obj_set(&g_cml, "enable_normal_emoji", 'z', (void *)(long)(g_emoji && !special));
    obj_set(&g_lml, "enable_kao_emoji", 'z', (void *)(long)g_kaomoji);
    obj_set(&g_lpi, "enable_kao_emoji", 'z', (void *)(long)g_kaomoji);
    obj_set(&g_cml, "enable_kao_emoji", 'z', (void *)(long)(g_kaomoji && !special));
    int text_rec = on && g_association && !special;
    obj_set(&g_cec, "enable_text_recommend", 'z', (void *)(long)text_rec);
    obj_set(&g_cec, "enable_voice_recorder", 'z', (void *)(long)text_rec);
    apply_session_host_flags();
    apply_group_sync_config();
}

/* 双拼方案：与官方 i0.m5 写入 SessionConfig.InputAugmenter.double_pin_solution 一致。 */
void apply_double_pin_config(void) {
    if (g_double_pin_solution < 0 || g_double_pin_solution > 7) g_double_pin_solution = 0;
    obj_set(&g_aug, "double_pin_solution", 'i', (void *)(long)g_double_pin_solution);
}

/* 辅助输入配置：对齐微信 i0.i5 / N2 / h1（模糊拼音、英文纠错、输入后联想）。 */
void apply_aux_config(void) {
    apply_double_pin_config();
    for (size_t i = 0; i < WETYPE_FUZZY_PAIRS_COUNT; i++) {
        obj_set(&g_aug, WETYPE_FUZZY_PAIRS[i].field, 'z',
                (void *)(long)((g_fuzzy_flags & WETYPE_FUZZY_PAIRS[i].flag) != 0));
    }
    obj_set(&g_sesscfg, "enable_english_assisted_spelling_correction", 'z',
            (void *)(long)g_english_autocorrect);
    obj_set(&g_sesscfg, "enable_auto_most_likely", 'z', (void *)(long)g_association);
    int text_rec = g_plus_mode && g_association && !is_special_keyboard_input();
    obj_set(&g_cec, "enable_text_recommend", 'z', (void *)(long)text_rec);
    obj_set(&g_cec, "enable_voice_recorder", 'z', (void *)(long)text_rec);
}

/* ---------- 命令读取 ----------
 * 自带缓冲的按行读取，以便在不阻塞的情况下查看管道里是否还有积压的命令。 */
static char g_in[8192];
static size_t g_in_len;

/* 缓冲区里没有完整行时读一次 fd 0；block=0 时只在可读时读。返回 0 表示没有新数据。 */
static int cmd_fill(int block) {
    if (!block) {
        struct pollfd pfd = {gwt_embedded ? gwt_cmd_fd : 0, POLLIN, 0};
        if (poll(&pfd, 1, 0) <= 0) return 0;
    }
    if (g_in_len == sizeof g_in) g_in_len = 0;   /* 超长行：丢弃 */
    ssize_t r;
    do r = read(gwt_embedded ? gwt_cmd_fd : 0, g_in + g_in_len, sizeof g_in - g_in_len); while (r < 0 && errno == EINTR);
    if (r <= 0) return 0;
    g_in_len += (size_t)r;
    return 1;
}

/* 取下一行（不含换行）。block=0 时没有完整行立即返回 0；阻塞模式下 EOF 返回 0。 */
int cmd_read(char *line, size_t cap, int block) {
    for (;;) {
        char *nl = memchr(g_in, '\n', g_in_len);
        if (nl) {
            size_t n = (size_t)(nl - g_in), keep = n < cap - 1 ? n : cap - 1;
            memcpy(line, g_in, keep);
            line[keep] = 0;
            g_in_len -= n + 1;
            memmove(g_in, nl + 1, g_in_len);
            return 1;
        }
        if (!cmd_fill(block)) return 0;
    }
}

/* 管道里是否已经有下一条完整的 B 命令（不消费）。 */
int cmd_next_is_batch(void) {
    while (!memchr(g_in, '\n', g_in_len))
        if (!cmd_fill(0)) return 0;
    return g_in_len > 2 && g_in[0] == 'B' && g_in[1] == ' ';
}

/* 十六进制字符 → 0..15，非法返回 -1。 */
int hexv(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

/* T9 按键组：唯一字母表，按数字键 '2'..'9' 索引。 */
const char *t9_group(int digit) {
    static const char *g[8] = {
        "abc","def","ghi","jkl","mno","pqrs","tuv","wxyz"
    };
    return (digit >= '2' && digit <= '9') ? g[digit - '2'] : NULL;
}

char *hex_to_alloc(const char *tok) {
    if (!tok || !strcmp(tok, "-")) return strdup("");
    size_t n = strlen(tok);
    if (n & 1) return NULL;
    char *out = malloc(n / 2 + 1);
    if (!out) return NULL;
    size_t w = 0;
    for (size_t i = 0; i < n; i += 2) {
        int hi = hexv(tok[i]), lo = hexv(tok[i + 1]);
        if (hi < 0 || lo < 0) { free(out); return NULL; }
        out[w++] = (char)((hi << 4) | lo);
    }
    out[w] = 0;
    return out;
}

/* 官方输入上下文入口：WxhldApi.set_text_around_cursor(session, TextAroundCursor, reason)。
 * 微信客户端在编辑区变化时构造 before/on/after/clipboard 并调用
 * engine/b.java:1419 D0 -> WxhldApi.set_text_around_cursor（reason 取
 * TextAroundCursorChangeReason；输入框切换=6）。会话重建后客户端会按新 session
 * 重发同一上下文，这里同样在 C 重建后重放。 */
void daemon_apply_context(void *h, long sid) {
    if (!g_tac_valid || !sid) return;
    void *fn = dlsym(h, "_Z22set_text_around_cursorP7_JNIEnvP8_jobjectlS2_i");
    if (!fn) fn = dlsym(h, "set_text_around_cursor");
    if (fn) ((void (*)(void *, void *, long, void *, int))fn)(g_env, NULL, sid, &g_tac, g_tac_reason);
    const char *before = obj_str_field(&g_tac, "before");
    const char *on = obj_str_field(&g_tac, "on");
    const char *after = obj_str_field(&g_tac, "after");
    const char *clip = obj_str_field(&g_tac, "clipboard");
    fprintf(stderr, "[daemon] text_around_cursor sid=%ld reason=%d fn=%p before=%zu on=%zu after=%zu clip=%zu\n",
            sid, g_tac_reason, fn, before ? strlen(before) : 0, on ? strlen(on) : 0,
            after ? strlen(after) : 0, clip ? strlen(clip) : 0);
}

/* ---------- daemon 主循环 ---------- */

int harness_net_login(void *h, const char *device_code) {
    void *initn = dlsym(h, "_Z12init_networkP7_JNIEnvP8_jobjectP8_jstring");
    void *login = dlsym(h, "_Z13network_loginP7_JNIEnvP8_jobjectS2_");
    if (!login) return -1;
    if (initn) {
        const char *wd = getenv("WETYPE_WORK_DIR");
        if (!wd || !*wd) wd = "/tmp/wetype-work";
        JObj *w = str_obj(wd);
        ((void (*)(void *, void *, void *))initn)(g_env, NULL, w);
    }
    static JObj ni;
    memset(&ni, 0, sizeof ni);
    ni.cls = "com/tencent/wxhld/info/NetworkInfo";
    const char *info = getenv("WETYPE_DEVICE_INFO");
    obj_set(&ni, "useDebugNet", 'z', (void *)0);
    obj_set(&ni, "logLevel", 'i', (void *)1);
    const char *app_ver = getenv("WETYPE_APP_VER");
    if (!app_ver || !*app_ver) return -1;
    obj_set(&ni, "appVer", 's', app_ver);
    obj_set(&ni, "deviceName", 's', info && *info ? info : "aarch64-linux");
    obj_set(&ni, "deviceCode", 's', device_code && *device_code ? device_code : "weboard");
    obj_set(&ni, "channelId", 's', "");
    ((void (*)(void *, void *, void *))login)(g_env, NULL, &ni);
    void *ok = dlsym(h, "_Z18is_login_status_okP7_JNIEnvP8_jobject");
    return ok ? (int)((long (*)(void *, void *))ok)(g_env, NULL) : -2;
}

/* ---------- main ---------- */
typedef int (*init_fn)(void *env, void *thiz, void *info);

/* 打印全部模块基址（崩溃地址归因用） */
static int print_module(struct dl_phdr_info *info, size_t size, void *data) {
    (void)size; (void)data;
    if (info->dlpi_name && *info->dlpi_name)
        printf("[map] %p %s\n", (void *)info->dlpi_addr, info->dlpi_name);
    return 0;
}

int jinterop_main(int argc, char **argv) {
    setvbuf(stdout, NULL, _IONBF, 0);
    setvbuf(stderr, NULL, _IONBF, 0);
    for (int i = 1; i < argc; i++)
        if (!strcmp(argv[i], "--daemon")) g_daemon_mode = 1;
    if (g_daemon_mode) {
        g_verbose = 0;                 /* [env] 日志全关 */
        if (gwt_embedded) {
            g_proto_fd = gwt_out_fd;   /* JNI bridge socketpair */
        } else {
            g_proto_fd = dup(1);       /* 协议走原 stdout */
            dup2(2, 1);                /* 引擎/库的所有 stdout 输出 → stderr */
        }
        setvbuf(stdout, NULL, _IONBF, 0);
    }
    const char *jni_lib = argc > 1 ? argv[1] : "runtime/libwxhld_jni.so";
    g_verbose = argc > 2 ? atoi(argv[2]) : 1;
    if (g_daemon_mode) g_verbose = 0;
    const char *app_ver = getenv("WETYPE_APP_VER");
    const char *package_type = getenv("WETYPE_PACKAGE_TYPE");
    if (!app_ver || !*app_ver || !package_type || !*package_type) {
        fprintf(stderr, "WETYPE_APP_VER and WETYPE_PACKAGE_TYPE are required\n");
        return 2;
    }

    void *h = dlopen(jni_lib, RTLD_NOW);
    if (!h) { printf("dlopen %s FAILED: %s\n", jni_lib, dlerror()); return 1; }
    printf("dlopen ok: %s\n", jni_lib);

    void *sym = dlsym(h, "_Z10initializeP7_JNIEnvP8_jobjectS2_");
    if (!sym) { printf("dlsym initialize FAILED: %s\n", dlerror()); return 1; }
    printf("initialize @ %p\n", sym);

    build_env();
    build_vm();

    dl_iterate_phdr(print_module, NULL);
    fflush(stdout);
    build_vm();

    /* 先走 JNI_OnLoad（注册日志回调/Native 方法表），再调 initialize */
    void *sym_onload = dlsym(h, "JNI_OnLoad");
    if (sym_onload) {
        int vr = ((onload_fn)sym_onload)((void *)&vmptr, NULL);
        printf("JNI_OnLoad -> %#x\n", vr);
        fflush(stdout);
    }

    /* 罐头 InitInfo：字段名来自胶水运行时自报家门 */
    memset(&g_initinfo, 0, sizeof g_initinfo);
    g_initinfo.magic = JO_MAGIC;
    g_initinfo.cls = CLS_INITINFO;
    static int platform_val = 1, devperf = 2;
    obj_set(&g_initinfo, "platform", 'i', (void *)(long)platform_val);
    /* 原生词库同步需要已配对设备的真实 uin；未启用同步时保持上游占位值 */
    obj_set(&g_initinfo, "uin", 's', getenv("WETYPE_UIN") && *getenv("WETYPE_UIN") ? getenv("WETYPE_UIN") : "123456789012345");
    {
        const char *wd = getenv("WETYPE_WORK_DIR");
        if (!wd || !*wd) wd = "/tmp/wetype-work";
        obj_set(&g_initinfo, "workDir", 's', wd);
        const char *sp = getenv("WETYPE_ASSET_DIR");
        if (!sp || !*sp) sp = ".deps/wechat-ime/assets";
        obj_set(&g_initinfo, "sourcePath", 's', sp);
    }
    obj_set(&g_initinfo, "appVer", 's', app_ver);
    obj_set(&g_initinfo, "systemVersion", 's',
            getenv("WETYPE_SYSTEM_VERSION") && *getenv("WETYPE_SYSTEM_VERSION")
                ? getenv("WETYPE_SYSTEM_VERSION") : "37");
    obj_set(&g_initinfo, "deviceName", 's',
            getenv("WETYPE_DEVICE_INFO") && *getenv("WETYPE_DEVICE_INFO")
                ? getenv("WETYPE_DEVICE_INFO") : "aarch64-linux");
    obj_set(&g_initinfo, "devicePerformance", 'i', (void *)(long)devperf);
    obj_set(&g_initinfo, "logLevel", 'i', (void *)(long)0);
    obj_set(&g_initinfo, "packageType", 'i', (void *)(long)atoi(package_type));
    obj_set(&g_initinfo, "debugLogConfig", 's', "{}");
    if (getenv("WETYPE_CLOUD_TIMEOUT_MS")) {
        static JObj expt, item, info;
        static JArr items;
        static void *elements[1], *keys[1], *entries[1];
        const char *timeout = getenv("WETYPE_CLOUD_TIMEOUT_MS");
        char *end = NULL;
        long value = timeout ? strtol(timeout, &end, 10) : 1500;
        if (timeout && (!*timeout || *end || value < 200 || value > 5000)) return 2;
        static char setting[16];
        snprintf(setting, sizeof setting, "%ld", value);
        expt.cls = "com/tencent/wxhld/info/AbTestExptInfo";
        item.cls = "com/tencent/wxhld/info/AbTestExptInfo$Item";
        info.cls = "com/tencent/wxhld/info/ExptInfo";
        g_expt_map.cls = "java/util/HashMap";
        g_expt_keys.cls = g_expt_entries.cls = "java/util/Set";
        g_expt_iter.cls = "java/util/Iterator";
        g_expt_entry.cls = "java/util/Map$Entry";
        keys[0] = str_obj("mmkb_cli_engine_cloud_time_out_ms");
        entries[0] = &g_expt_entry;
        g_expt_key_array = (JArr){keys, 1};
        g_expt_entry_array = (JArr){entries, 1};
        obj_set(&g_expt_entry, ".key", 'o', keys[0]);
        obj_set(&g_expt_entry, ".value", 'o', str_obj(setting));
        obj_set(&info, "hit_type", 'l', (void *)4);
        obj_set(&item, "params", 'o', &g_expt_map);
        obj_set(&item, "expt_info", 'o', &info);
        elements[0] = &item; items = (JArr){elements, 1};
        obj_set(&expt, "items", 'o', &items);
        obj_set(&g_initinfo, "exptInfo", 'o', &expt);
    }
    /* WevisDeviceScoreInfo：浮点分数不能为 0，否则 BLAS 零尺寸崩溃 */
    {
        static JObj wevis; static float cpu_s = 1.0f, gpu_s = 1.0f;
        memset(&wevis, 0, sizeof wevis);
        wevis.cls = "com/tencent/wxhld/info/WevisDeviceScoreInfo";
        obj_set(&wevis, "cpu_score", 'f', &cpu_s);
        obj_set(&wevis, "gpu_score", 'f', &gpu_s);
        obj_set(&g_initinfo, "wevisDeviceScoreInfo", 'o', &wevis);
    }

    printf("calling initialize(env, NULL, InitInfo{platform=1,user_id=10000001})...\n");
    fflush(stdout);
    int r = ((init_fn)sym)(g_env, NULL, &g_initinfo);
    printf("initialize -> %d (0x%x)\n", r, r);
    fflush(stdout);

    /* 等引擎异步初始化日志 */
    printf("--- brief async init wait ---\n");
    fflush(stdout);
    usleep(300000);

    /* 词库加载：DictInfo{ path, id:I(type), version:I, assetManager }，元数据来自 index.json */
    void *sym_cd = dlsym(h, "_Z11config_dictP7_JNIEnvP8_jobjectP13_jobjectArrayP8_jstring");
    if (sym_cd) {
        const char *dict_dir = getenv("WETYPE_DICT_DIR");
        if (!dict_dir || !*dict_dir)
            dict_dir = ".deps/wechat-ime/assets/config/beta";
        if (!dict_table_load(dict_dir)) { fprintf(stderr, "[dict] no dictionary table\n"); return 4; }
        static void *elems[64];
        int dn = 0;
        /* 环境变量 WETYPE_SKIP_DICTS="a.bin,b.bin" 可跳过指定词库（二分定位用） */
        /* hp_base（超参）必须最先加载：图初始化依赖超参先行 */
        unsigned order[MAX_DICTS], on = 0;
        for (int i = 0; i < g_dict_n; i++)
            if (!strcmp(g_dict_table[i].name, "hp_base.bin")) order[on++] = i;
        for (int i = 0; i < g_dict_n; i++)
            if (strcmp(g_dict_table[i].name, "hp_base.bin")) order[on++] = i;
        for (int ii = 0; ii < on && dn < 64; ii++) {
            int i = (int)order[ii];
            static char paths[64][600];
            if (dict_skipped(g_dict_table[i].name)) { printf("  [skip] %s\n", g_dict_table[i].name); continue; }
            if (g_dict_table[i].is_cell) continue;
            JObj *di = obj_new("com/tencent/wxhld/info/DictInfo");
            snprintf(paths[dn], sizeof paths[dn], "%s/%s", dict_dir, g_dict_table[i].name);
            obj_set(di, "path", 's', paths[dn]);
            obj_set(di, "id", 'i', (void *)(long)g_dict_table[i].type);
            obj_set(di, "version", 'i', (void *)(long)g_dict_table[i].version);
            elems[dn] = di;
            dn++;
        }
        static JArr g_arr; g_arr.elem = elems; g_arr.len = dn;
        printf("calling config_dict(%d dicts)...\n", dn);
        fflush(stdout);
        if (mkdir("/tmp/wetype-work", 0755) && errno != EEXIST) {}
        static char udpath[600];
        {
            const char *wd = getenv("WETYPE_WORK_DIR");
            if (!wd || !*wd) wd = "/tmp/wetype-work";
            snprintf(udpath, sizeof udpath, "%s/userdict", wd);
        }
        static JObj g_userdict;
        memset(&g_userdict, 0, sizeof g_userdict);
        g_userdict.cls = "java/lang/String";
        obj_set(&g_userdict, ".str", 's', udpath);
        int cr = ((int (*)(void *, void *, void *, void *))sym_cd)(g_env, NULL, &g_arr, &g_userdict);
        printf("config_dict -> %d\n", cr);
        void *add_cell = dlsym(h, "_Z13add_cell_dictP7_JNIEnvP7_jclassP8_jstringiP8_jobject");
        for (int i = 0; i < g_dict_n; i++) {
            if (!g_dict_table[i].is_cell || dict_skipped(g_dict_table[i].name)) continue;
            if (!add_cell) { fprintf(stderr,"[dict] add_cell_dict missing\n"); return 3; }
            char path[600];snprintf(path,sizeof path,"%s/%s",dict_dir,g_dict_table[i].name);
            JObj *str=str_obj(path);
            int ok=((int (*)(void *,void *,void *,int,void *))add_cell)(g_env,NULL,str,g_dict_table[i].type,NULL);
            fprintf(stderr,"[dict] add_cell_dict type=%d result=%d\n",g_dict_table[i].type,ok);
            if (!ok) return 3;
        }
        fflush(stdout);
        usleep(400000);
    }

    /* 会话链路：让胶水自报 SessionConfig 字段 */
    cos_start(h,g_env);
    void *sym_cs = dlsym(h, "_Z14create_sessionP7_JNIEnvP8_jobjectS2_");
    if (sym_cs) {
        build_sesscfg_nested();
        memset(&g_sesscfg, 0, sizeof g_sesscfg);
        g_sesscfg.cls = "com/tencent/wxhld/info/SessionConfig";
        /* 真实 app 的 SessionConfig 默认值（keyboard_type=0 即拼音） */
        obj_set(&g_sesscfg, "app_name", 's', "com.tencent.mm");
        /* 嵌套默认值先放入；下面的云候选和原生同步在同一对象上覆盖相应字段。 */
        obj_set(&g_sesscfg, "cloud_engine_config", 'o', &g_cec);
        obj_set(&g_sesscfg, "group_sync_info", 'o', &g_gsi);
        obj_set(&g_sesscfg, "app_scene", 'i', (void *)0);
        obj_set(&g_sesscfg, "text_place_holder", 's', "");
        static int kb_type = 0;
        { const char *kb = getenv("WETYPE_KB"); if (kb) kb_type = atoi(kb); }
        obj_set(&g_sesscfg, "keyboard_type", 'i', (void *)(long)kb_type);
        obj_set(&g_sesscfg, "with_async_session_wrapper", 'z', (void *)1);
        obj_set(&g_sesscfg, "with_search_candidate_instantly_session_wrapper", 'z', (void *)1);
        obj_set(&g_sesscfg, "enable_pre_input", 'z', (void *)1);
        obj_set(&g_sesscfg, "enable_auto_most_likely", 'z', (void *)1);
        obj_set(&g_sesscfg, "enable_user_hot_word_recommend", 'z', (void *)1);
        obj_set(&g_sesscfg, "enable_hw_rare_words", 'z', (void *)1);
        /* 官方客户端 ime_enable_plus_mode=true（实际开启）时走云输入分支：
         * enable_local_correction 保持 false，本地纠错关闭，启用
         * enable_cloud_correction；关闭云输入时才回退本地纠错（见 CLOUD 命令）。 */
        obj_set(&g_sesscfg, "enable_local_correction", 'z', (void *)0);
        obj_set(&g_sesscfg, "input_augmenter", 'o', &g_aug);
        obj_set(&g_sesscfg, "local_most_likely_config", 'o', &g_lml);
        obj_set(&g_sesscfg, "local_process_input_config", 'o', &g_lpi);
        apply_plus_config();
        apply_aux_config();
        printf("calling create_session(env, NULL, SessionConfig{app_name=com.tencent.mm,kb=0})...\n");
        fflush(stdout);
        long sid = ((long (*)(void *, void *, void *))sym_cs)(g_env, NULL, &g_sesscfg);
        printf("create_session -> %ld\n", sid);
        fflush(stdout);
        /* 非 daemon 的一次性探针保留；daemon 只承接 JNI onBatchEvent。 */
        void *sym_asl = dlsym(h, "wxime_add_session_listener");
        if (!sym_asl) sym_asl = dlsym(h, "_Z24wxime_add_session_listenerlPFvPvS_iiES_");
        if (sym_asl && !g_daemon_mode) {
            printf("registering probe listener on session %ld...\n", sid);
            fflush(stdout);
            ((void (*)(long, void *, void *))sym_asl)(sid, (void *)probe_listener, (void *)0x1234);
            printf("probe listener registered\n");
            fflush(stdout);
        } else if (!g_daemon_mode) {
            printf("wxime_add_session_listener NOT FOUND\n");
        }

        if (g_daemon_mode) run_daemon(h, sid);   /* 不返回 */

        if (g_daemon_mode) goto one_shot_done;   /* daemon 已接管 */
        void *sym_pi = dlsym(h, "_Z13process_inputP7_JNIEnvP8_jobjectlP8_jstringP11_jbyteArray");
        if (sid > 0 && sym_pi) {
            /* WETYPE_INPUT 支持 ';' 分隔的多段输入（逐键） */
            const char *input_str = getenv("WETYPE_INPUT");
            if (!input_str) input_str = "d nihao";
            char seqbuf[1024];
            snprintf(seqbuf, sizeof seqbuf, "%s", input_str);
            for (char *tok = strtok(seqbuf, ";"); tok; tok = strtok(NULL, ";")) {
                static JObj g_inputs[64]; static int gi = 0;
                if (gi >= 64) break;
                JObj *g_input = &g_inputs[gi++];
                memset(g_input, 0, sizeof *g_input);
                g_input->cls = "java/lang/String";
                obj_set(g_input, ".str", 's', tok);
                printf("process_input(sid=%ld, \"%s\")...\n", sid, tok);
                fflush(stdout);
                int pr = ((int (*)(void *, void *, long, void *, void *))sym_pi)(g_env, NULL, sid, g_input, NULL);
                printf("  -> %d\n", pr);
                fflush(stdout);
                usleep(120000);
            }
            usleep(400000);

            /* dump 胶水层构造的 Java 对象（找 CandidateList.newIterator） */
            dump_all_objs();

            /* 取候选词 */
            void *sym_cg = dlsym(h, "_Z15candidate_get_nP7_JNIEnvP8_jobjectli");
            if (sym_cg && !getenv("WETYPE_NO_CAND") && 1) {
                /* 注意：candidate_get_n 的 long 参数是 ITERATOR（非 session id） */
                printf("calling candidate_get_n(iterator=%#lx, n=10)...\n", (unsigned long)g_last_iterator);
                fflush(stdout);
                void *arr = ((void *(*)(void *, void *, long, int))sym_cg)(g_env, NULL, g_last_iterator, 10);
                if (arr) {
                    JArr *a = (JArr *)arr;
                    printf("=== got %d candidates ===\n", a->len);
                    for (int i = 0; i < a->len; i++) {
                        printf("  candidate[%d]:\n", i);
                        dump_obj((JObj *)a->elem[i]);
                    }
                } else {
                    printf("candidate_get_n -> NULL\n");
                }
                fflush(stdout);
            }
        }

    }
one_shot_done:
    printf("--- done, _exit ---\n");
    fflush(stdout);
    if (gwt_embedded) return 0;
    _exit(0);
}
