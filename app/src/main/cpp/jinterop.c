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
 * 按键请求泄漏 ~1-2MB（候选对象 + 回调路径对象），见 scripts/test_memory_leak.py */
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

#define ENV_SLOTS 300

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

typedef struct { const char *name; char type; /* s,i,l,f,z,o */ char owned; const void *val; } JField;
typedef struct JObj { unsigned long magic; const char *cls; JField f[48]; int n; } JObj;
typedef struct { unsigned long magic; unsigned char *data; long len; } JBytes;
#define JB_MAGIC 0x4a42595445530001UL
#define JO_MAGIC 0x4a4f424a45435401UL
typedef struct { const char *name; char type; const char *sig; } JIDToken;   /* jfieldID/jmethodID */

static int harness_net_login(void *h, const char *device_code);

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
typedef enum { R_JOBJ, R_JARR, R_JBYTES } RKind;
typedef struct { void **elem; int len; } JArr;
typedef struct { void *p; RKind k; long t; int pin; } REnt;
static pthread_mutex_t g_reg_mu = PTHREAD_MUTEX_INITIALIZER;
static REnt *g_reg = NULL;
static size_t g_regn = 0, g_regcap = 0;
static size_t g_reg_keep_from = 0;   /* daemon 启动时的登记数：之前的永不回收 */
static long g_gc_grace_ms = 3000;
static int g_gc_off = 0, g_gc_debug = 0;
static unsigned long g_gc_freed = 0;
static unsigned long g_pin_calls = 0;   /* NewGlobalRef 次数（诊断 pin 泄漏） */

static long mono_ms(void);   /* 定义在 daemon 区，这里前向声明 */
static JBytes *g_last_bytes;  /* 最近创建的 byte[]（String([B) 构造用）；定义提前到回收区 */

static void reg_add(void *p, RKind k) {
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
static void reg_pin(void *p, int delta) {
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
static int reg_release(void *p) {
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
static void reg_sweep(void) {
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

static int g_verbose = 1;
#define LOG(...) do { if (g_verbose) { printf("[env] " __VA_ARGS__); fflush(stdout);} } while (0)

/* ---------- 罐头数据 ---------- */
static JObj g_initinfo;
static JObj g_group_info;     /* 原生词库同步的 GroupSyncInfo，SessionConfig 与 group_info_changed 共用 */
static const char *CLS_INITINFO = "com/tencent/wxhld/info/InitInfo";

/* Java byte[] 模拟 */

/* 有界登记表仅用于事后 dump；运行时类型识别通过 JObj 自身 magic 标记。 */
static JObj *obj_new(const char *cls) {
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
static void obj_setf(JObj *o, const char *name, char type, const void *val, char owned) {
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
static void obj_set(JObj *o, const char *name, char type, const void *val) {
    obj_setf(o, name, type, val, 0);
}
static long f2bits(float x) { long b = 0; memcpy(&b, &x, sizeof x); return b; }
static JField *obj_get(JObj *o, const char *name) {
    for (int i = 0; i < o->n; i++)
        if (!strcmp(o->f[i].name, name)) return &o->f[i];
    return NULL;
}
static long long obj_long_field(JObj *o, const char *name, long long def) {
    JField *f = o ? obj_get(o, name) : NULL;
    if (!f) return def;
    if (f->type == 'l' || f->type == 'i' || f->type == 'z')
        return (long long)(intptr_t)f->val;
    return def;
}
static int obj_int_field(JObj *o, const char *name, int def) {
    long long v = obj_long_field(o, name, (long long)def);
    return (int)v;
}

/* jstring 直接用 JObj 承载，约定字段名 ".str" */
static JObj *str_obj(const char *s) {
    JObj *o = obj_new("java/lang/String");
    obj_set(o, ".str", 's', s);
    return o;
}


/* ---------- JNIEnv 实现 ---------- */
static void *stub_default(void) {
    void *lr = __builtin_return_address(0);
    LOG("UNIMPL slot called (lr=%p)\n", lr);
    return 0;
}

/* 对象数组：JObj 伪装，cls="[L..."，元素存字段里（定义已提前到回收区） */


/* ---- 候选文本提取与顺序 dump ---- */
static int is_jobj(void *p);

static char g_syll_opts[32][64];   /* 当前输入单元的可选音节（SyllableV2） */
static char g_syll_ids[32][160];   /* 对应的 Syllable.id（hex，用于 syllable hint） */
static int g_syll_n = 0;
static pthread_mutex_t g_syll_mu = PTHREAD_MUTEX_INITIALIZER;
static long g_active_sid;   /* 定义在 daemon 区，捕获回调早于它 */
static int g_ct_n;          /* 定义在 daemon 区，cand_pinyin 诊断用 */
static void *g_sym_syl;     /* look_up_syllable_by_word（daemon 启动时解析） */
static char g_last_input[128];   /* 最近一次采用的候选事件对应输入 */
static pthread_mutex_t g_input_mu = PTHREAD_MUTEX_INITIALIZER;
static void set_last_input(const char *value) {
    pthread_mutex_lock(&g_input_mu);
    snprintf(g_last_input, sizeof g_last_input, "%s", value ? value : "");
    pthread_mutex_unlock(&g_input_mu);
}
static void copy_last_input(char *out, size_t cap) {
    if (!out || cap == 0) return;
    pthread_mutex_lock(&g_input_mu);
    snprintf(out, cap, "%s", g_last_input);
    pthread_mutex_unlock(&g_input_mu);
}
static const char *g_t9_pattern; /* T9：本次按键数字串（如 "64"） */
static const char *t9_group(int digit);
static int t9_pattern_matches(const char *pattern, const char *input) {
    if (!pattern || !input) return 0;
    size_t n = strlen(pattern);
    if (strlen(input) != n) return 0;
    for (size_t i = 0; i < n; i++) {
        const char *grp = t9_group((unsigned char)pattern[i]);
        if (!grp || !strchr(grp, input[i])) return 0;
    }
    return 1;
}
static int t9_input_matches(const char *input) {
    return t9_pattern_matches(g_t9_pattern, input);
}
static char t9_digit_for(char c) {
    if (c >= 'A' && c <= 'Z') c = (char)(c + 32);
    static const char *const groups[8] = {
        "abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz"
    };
    for (int d = 0; d < 8; d++) {
        if (strchr(groups[d], c)) return (char)('2' + d);
    }
    return 0;
}
static char g_pending_input[512]; /* PendingInputV2 的完整输入串（顶部拼音） */
static void *g_env;         /* 定义在 env 布表区，音节查询早于它 */

static const char *cand_text(JObj *c) {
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
static void cand_pinyin(JObj *c, char *out, size_t cap) {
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
static void word_syllables(const char *word, char *out, size_t cap) {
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
static void capture_syllables(long sid, void *events) {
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
static void clear_syllables(void) {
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
static char *g_clsreg[2048]; static int g_clsrn;
static const char *cls_name(void *jclass) {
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
static int g_daemon_mode = 0;
static int g_proto_fd = 1;             /* 协议输出 fd（原 stdout） */
/* Set by jni_bridge.c when the harness runs inside the app process. */
extern int gwt_embedded;
extern int gwt_cmd_fd;
extern int gwt_out_fd;
extern void gwt_engine_event(const char *input, int known);
extern void gwt_cloud_event(void);
extern int gwt_has_glyph(const char *text);
static pthread_mutex_t g_cand_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_cand_cv = PTHREAD_COND_INITIALIZER;
static unsigned long g_cand_callback_count = 0;
/* 候选事件队列：引擎异步搜索，一次 B 可能先收到旧输入的候选。每个事件带上
 * 同批 PendingInput.match 拼出的输入串，daemon 只回复与已发送按键一致的那个。 */
#define CAND_QUEUE 32
typedef struct { long it, sid; uint32_t version; int type; int known; char input[256]; char internal[512]; } CandEvent;
static long g_active_sid;
static uint32_t g_native_version;
static void *g_native_dci, *g_env;
static __thread JObj *g_local_obj;
/* CloudEngineResult 的字段设置与回调可能跨线程，必须全局保存。 */
static JObj *g_cloud_obj;
static __thread long g_callback_sid;
static uint32_t event_version(JObj *obj) {
    JField *f=obj ? obj_get(obj,"version") : NULL;
    return f ? (uint32_t)(uintptr_t)f->val : 0;
}
static void release_event(long it) {
    if(it && g_native_dci)((void (*)(void *,void *,long))g_native_dci)(g_env,NULL,it);
}

static CandEvent g_cand_q[CAND_QUEUE];
static int g_cand_qn = 0;

/* 候选事件入队（调用方持有 g_cand_mu）；队列满时丢弃最旧事件并返回其 iterator。 */
static long cand_queue_push_locked(const CandEvent *ev) {
    long dropped = 0;
    if (g_cand_qn == CAND_QUEUE) {
        dropped = g_cand_q[0].it;
        memmove(g_cand_q, g_cand_q + 1, sizeof g_cand_q[0] * (CAND_QUEUE - 1));
        g_cand_qn--;
    }
    g_cand_q[g_cand_qn++] = *ev;
    return dropped;
}

/* 线程安全入队；丢弃的 iterator 在锁外归还引擎。 */
static long cand_queue_push(const CandEvent *ev) {
    pthread_mutex_lock(&g_cand_mu);
    long dropped = cand_queue_push_locked(ev);
    pthread_mutex_unlock(&g_cand_mu);
    if (dropped) release_event(dropped);
    return dropped;
}
/* 云端联想结果队列（onCloudEngineResult 的 iterator）。
 * 候选事件队列只收本地 CandidateList；云端 MostLikely 结果单独按 session 保存，
 * 由 A（联想）或 CA（晚到云联想）命令读取并归还 iterator。 */
#define CLOUD_QUEUE 8
typedef struct { long it, sid; int type; int version; char input[128]; } CloudEvent;
static CloudEvent g_cloud_q[CLOUD_QUEUE];
static int g_cloud_qn = 0;
/* PendingInputV2.pendingInputs 的完整可见文本（含 PendingSelectedText 的
 * 分隔符 `'` 等非字母字符；官方客户端 e1.h 用同样字段拼组合串）。
 * 其中字母子序列用于精确匹配已送按键，完整文本用于把候选的
 * cover_input_len（引擎内部字符坐标）换算成用户实际字母数。 */
static __thread char g_pi_acc[512];           /* 当前批 PendingInput 可见文本累积 */
static __thread char g_pi_cov[512];           /* 参与 cover 坐标的文本（不含已转换中文段） */
static __thread char g_pi_vis[512];           /* 最近一次完整 cover 坐标文本 */
static __thread char g_pi_last[256];          /* 最近一次完整可见文本的字母序列 */
static __thread int g_pi_have = 0;
static __thread long g_pend_it = 0;           /* 已写入 newIterator、尚未回调的候选 */
static __thread int g_pend_known = 0;
static __thread char g_pend_input[256];
static __thread char g_pend_internal[512];
static char g_fetch_internal[512];            /* 本次 fetch 对应候选事件的内部输入串 */
static void proto_printf(const char *fmt, ...) {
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
static char *hex_dup(const char *s) {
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
static long probe_listener(long a0, long a1, long a2, long a3) {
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
            dropped = cand_queue_push_locked(&ev);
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

static void *F_FindClass(void *env, const char *name) {
    LOG("FindClass(\"%s\")\n", name);
    for (int i = 0; i < g_clsrn; i++) if (!strcmp(g_clsreg[i], name)) { LOG("  -> %p (cached)\n", (void *)&g_clsreg[i]); return &g_clsreg[i]; }
    if (g_clsrn < 2048) { g_clsreg[g_clsrn] = strdup(name); LOG("  -> %p (new)\n", (void *)&g_clsreg[g_clsrn]); return &g_clsreg[g_clsrn++]; }
    LOG("  -> NULL (注册表满!)\n");
    return NULL;
}
/* field/method ID 缓存：同一 (cls,name,sig) 只发一个 token。
 * 胶水层自身也缓存，但重复查询时不再重复分配，彻底封死 token 泄漏。 */
static void *token_cache(void *cls, const char *name, const char *sig, char kind) {
    static struct { void *cls; const char *name; const char *sig; char kind; void *tok; } cache[8192];
    static int n;
    for (int i = 0; i < n; i++)
        if (cache[i].cls == cls && cache[i].kind == kind &&
            !strcmp(cache[i].name, name) && !strcmp(cache[i].sig, sig ? sig : ""))
            return cache[i].tok;
    JIDToken *t = malloc(sizeof(JIDToken));
    if (!t) return NULL;
    t->name = strdup(name);
    t->type = kind;
    t->sig = strdup(sig ? sig : "");
    if (n < 8192) {
        cache[n].cls = cls; cache[n].name = t->name; cache[n].sig = t->sig;
        cache[n].kind = kind; cache[n].tok = t; n++;
    }
    return t;
}
static void *F_GetFieldID(void *env, void *cls, const char *name, const char *sig) {
    LOG("GetFieldID(%s, %s, %s)\n", cls_name(cls), name, sig);
    char kind = sig && sig[0] == 'L' ? 'o' : sig ? sig[0] : 'x';
    return token_cache(cls, name, sig, kind);
}
static void *F_GetStaticFieldID(void *env, void *cls, const char *name, const char *sig) {
    return F_GetFieldID(env, cls, name, sig);
}
static void *F_GetObjectField(void *env, void *obj, JIDToken *id) {
    LOG("GetObjectField(%s.%s)\n", obj ? ((JObj *)obj)->cls : "null", id ? id->name : "?");
    if (!obj) return NULL;
    JField *f = obj_get((JObj *)obj, id->name);
    if (f && (f->type == 'o' || f->type == 's')) {
        if (f->type == 's') return str_obj((const char *)f->val);
        return (void *)f->val;
    }
    /* auto-complete：缺失字段按签名生成空对象/空串/空数组，杜绝 null 入引擎。
     * 全部用 pin 住的单例：引擎可能长期持有，重复调用不再新建（防泄漏+防悬空） */
    const char *sig = id ? id->sig : "";
    if (!strcmp(sig, "Ljava/lang/String;")) {
        static JObj *empty_str;
        if (!empty_str) { empty_str = str_obj(""); reg_pin(empty_str, 1); }
        return empty_str;
    }
    if (sig[0] == '[') {
        static JArr empty_arr;   /* 静态：不在登记表，永不被回收 */
        empty_arr.elem = NULL; empty_arr.len = 0;
        return &empty_arr;
    }
    if (sig[0] == 'L') {
        static JObj *objs[32]; static const char *sigs[32]; static int cn;
        for (int i = 0; i < cn; i++) if (!strcmp(sigs[i], sig)) return objs[i];
        if (cn < 32) {
            const char *in = sig + 1;
            char clsname[96]; int k;
            for (k = 0; k < 95 && in[k] && in[k] != ';'; k++) clsname[k] = in[k];
            clsname[k] = 0;
            JObj *o = obj_new(clsname);
            reg_pin(o, 1);
            sigs[cn] = o->cls; objs[cn] = o; cn++;
            return o;
        }
    }
    return NULL;
}
static long F_GetIntField(void *env, void *obj, JIDToken *id) {
    LOG("GetIntField(%s.%s)\n", obj ? ((JObj *)obj)->cls : "null", id ? id->name : "?");
    if (!obj) return 0;
    JField *f = obj_get((JObj *)obj, id->name);
    return f && f->type == 'i' ? (long)f->val : 0;
}
static long F_GetLongField(void *env, void *obj, JIDToken *id) {
    LOG("GetLongField(%s.%s)\n", obj ? ((JObj *)obj)->cls : "null", id ? id->name : "?");
    if (!obj) return 0;
    JField *f = obj_get((JObj *)obj, id->name);
    return f && f->type == 'l' ? (long)f->val : 0;
}
static double F_GetFloatField(void *env, void *obj, JIDToken *id) {
    if (!obj) return 0;
    JField *f = obj_get((JObj *)obj, id->name);
    if (!f || f->type != 'f') return 0;
    long b = (long)f->val; float fv; memcpy(&fv, &b, sizeof fv);
    return fv;
}
static long F_GetBooleanField(void *env, void *obj, JIDToken *id) {
    long r = 0;
    if (obj) {
        JField *f = obj_get((JObj *)obj, id->name);
        r = (f && f->type == 'z') ? (long)f->val : 0;
    }
    LOG("GetBooleanField(%s.%s) = %ld\n",
        obj ? ((JObj *)obj)->cls : "null", id ? id->name : "?", r);
    return r;
}
static const char *F_GetStringUTFChars(void *env, void *jstr, unsigned char *isCopy) {
    if (isCopy) *isCopy = 1;
    if (!jstr) return NULL;
    JField *f = obj_get((JObj *)jstr, ".str");
    const char *s = f ? (const char *)f->val : "";
    char *copy = strdup(s);   /* 消费者/引擎会 free，必须 malloc */
    LOG("GetStringUTFChars -> \"%s\" (%p)\n", copy, (void *)copy);
    return copy;
}
static void F_ReleaseStringUTFChars(void *env, void *jstr, const char *c) {
    /* no-op：胶水可能先存指针再 Release，提前 free 会产生悬空指针 */
}
static void *F_NewStringUTF(void *env, const char *s) {
    LOG("NewStringUTF(\"%s\")\n", s ? s : "");
    return str_obj(s ? s : "");
}
static void *F_GetMethodID(void *env, void *cls, const char *name, const char *sig) {
    LOG("GetMethodID(%s, %s, %s)\n", cls_name(cls), name, sig);
    return token_cache(cls, name, sig, 'm');
}
/* 仅用于 InitInfo.exptInfo 的单项参数表，静态对象随引擎进程存在。 */
static JObj g_expt_map, g_expt_keys, g_expt_entries, g_expt_iter, g_expt_entry;
static JArr g_expt_key_array, g_expt_entry_array;
static void *expt_map_call(void *obj, JIDToken *id, void *key) {
    if (!obj || !id) return NULL;
    if (obj == &g_expt_map) {
        if (!strcmp(id->name, "keySet")) return &g_expt_keys;
        if (!strcmp(id->name, "entrySet")) return &g_expt_entries;
        if (!strcmp(id->name, "get") && key) {
            JField *s = obj_get(key, ".str");
            if (s && !strcmp(s->val, "mmkb_cli_engine_cloud_time_out_ms"))
                return (void *)obj_get(&g_expt_entry, ".value")->val;
        }
    }
    if (obj == &g_expt_keys || obj == &g_expt_entries) {
        JArr *array = obj == &g_expt_keys ? &g_expt_key_array : &g_expt_entry_array;
        if (!strcmp(id->name, "toArray")) return array;
        if (!strcmp(id->name, "iterator")) {
            obj_set(&g_expt_iter, ".array", 'o', array);
            obj_set(&g_expt_iter, ".remaining", 'i', (void *)1);
            return &g_expt_iter;
        }
    }
    if (obj == &g_expt_iter && !strcmp(id->name, "next")) {
        obj_set(&g_expt_iter, ".remaining", 'i', (void *)0);
        JArr *array = (JArr *)obj_get(&g_expt_iter, ".array")->val;
        return array->elem[0];
    }
    if (obj == &g_expt_entry) {
        if (!strcmp(id->name, "getKey")) return (void *)obj_get(&g_expt_entry, ".key")->val;
        if (!strcmp(id->name, "getValue")) return (void *)obj_get(&g_expt_entry, ".value")->val;
    }
    return NULL;
}
static void *F_CallObjectMethod(void *env, void *obj, JIDToken *id, ...) {
    void *key = NULL;
    if (obj == &g_expt_map && id && !strcmp(id->name, "get")) {
        va_list args; va_start(args, id); key = va_arg(args, void *); va_end(args);
    }
    return expt_map_call(obj, id, key);
}
static void *F_CallObjectMethodV(void *env, void *obj, JIDToken *id, va_list args) {
    return expt_map_call(obj, id,
        obj == &g_expt_map && id && !strcmp(id->name, "get") ? va_arg(args, void *) : NULL);
}
static void *F_CallObjectMethodA(void *env, void *obj, JIDToken *id, const jvalue *args) {
    return expt_map_call(obj, id,
        obj == &g_expt_map && id && !strcmp(id->name, "get") && args ? args[0].l : NULL);
}
static unsigned char F_CallBooleanMethod(void *env, void *obj, JIDToken *id, ...) {
    return obj == &g_expt_iter && id && !strcmp(id->name, "hasNext") &&
        (long)obj_get(&g_expt_iter, ".remaining")->val != 0;
}
static void F_CallVoidMethod(void *env, void *obj, JIDToken *id, ...) {
    LOG("CallVoidMethod(%s.%s)\n", obj ? ((JObj *)obj)->cls : "null", id ? id->name : "?");
}
static long F_CallIntMethod(void *env, void *obj, JIDToken *id, ...) {
    if ((obj == &g_expt_map || obj == &g_expt_keys || obj == &g_expt_entries) &&
        id && !strcmp(id->name, "size")) return 1;
    LOG("CallIntMethod(%s.%s) -> 0\n", obj ? ((JObj *)obj)->cls : "null", id ? id->name : "?");
    return 0;
}
static void *F_NewGlobalRef(void *env, void *o) { reg_pin(o, 1); return o; }
/* 判断是否为模拟 jobject。不要依赖 g_objs：那只是有界诊断目录。 */
static int is_jobj(void *p) {
    if (!p) return 0;
    return ((JObj *)p)->magic == JO_MAGIC;
}
/* 引擎在每批候选回调前推送 PendingInputV2.pendingInputs（PendingInput[]）。
 * 官方客户端 e1.h 从各子类的可见字段拼组合串：PendingSelectedText.text、
 * PendingExactlyMatch.match、PendingDeletion.deleted、PendingReplacement.from、
 * PendingExchange.left（PendingSeparator/InternalCursor 无文本）。
 * 这里在引擎线程里累积完整可见文本，写 newIterator 时与该 iterator 绑定：
 * 字母子序列用于严格匹配已送按键，完整文本用于换算 cover_input_len。 */
static void pending_input_field(JObj *obj, const char *name, void *val) {
    if (!obj || !obj->cls) return;
    if (!strcmp(name, "pendingInputs")) {
        pthread_mutex_lock(&g_cand_mu);
        memcpy(g_pi_vis, g_pi_cov, sizeof g_pi_vis);
        size_t n = 0;
        for (const char *p = g_pi_acc; *p && n + 1 < sizeof g_pi_last; ++p) {
            char c = *p;
            if (c >= 'A' && c <= 'Z') c = (char)(c + 32);
            if (c >= 'a' && c <= 'z') g_pi_last[n++] = c;
        }
        g_pi_last[n] = 0;
        g_pi_acc[0] = 0;
        g_pi_cov[0] = 0;
        g_pi_have = 1;
        pthread_mutex_unlock(&g_cand_mu);
        return;
    }
    const char *want = NULL;
    if (strstr(obj->cls, "PendingSelectedText")) want = "text";
    else if (strstr(obj->cls, "PendingExactlyMatch")) want = "match";
    else if (strstr(obj->cls, "PendingDeletion")) want = "deleted";
    else if (strstr(obj->cls, "PendingReplacement")) want = "from";
    else if (strstr(obj->cls, "PendingExchange")) want = "left";
    else if (strstr(obj->cls, "PendingSeparator")) want = "text";
    if (!want || strcmp(name, want)) return;
    JField *sf = is_jobj(val) ? obj_get((JObj *)val, ".str") : NULL;
    if (!sf || !sf->val) return;
    const char *str = (const char *)sf->val;
    pthread_mutex_lock(&g_cand_mu);
    size_t n = strlen(g_pi_acc);
    for (const char *p = str; *p && n + 1 < sizeof g_pi_acc; ++p)
        g_pi_acc[n++] = *p;
    g_pi_acc[n] = 0;
    /* cover_input_len 以未转换输入的字符坐标为基准：已选中的中文段不参与
     * 坐标，hint 产生的拼音选中文本（如 "ni'"）仍属于输入坐标。注意有
     * syllable hint 时选词后引擎会把已转换中文与剩余待选拼音合并进同一个
     * PendingSelectedText（如 "测试yi'x"），因此这里按字符过滤非 ASCII，
     * 不能因字符串含中文就整段丢弃（否则 g_pi_cov 为空，cover 退化成全部
     * 剩余字母，短选「一」会吞掉后面的「x」）。 */
    size_t m = strlen(g_pi_cov);
    for (const unsigned char *p = (const unsigned char *)str; *p && m + 1 < sizeof g_pi_cov; ++p) {
        if (*p >= 0x80) continue;
        g_pi_cov[m++] = (char)*p;
    }
    g_pi_cov[m] = 0;
    pthread_mutex_unlock(&g_cand_mu);
}
static void F_SetObjectField(void *env, void *obj, JIDToken *id, void *val) {
    LOG("SetObjectField(%s.%s)\n", is_jobj(obj) ? ((JObj *)obj)->cls : "?", id ? id->name : "?");
    if (!is_jobj(obj)) return;
    JObj *o = (JObj *)obj;
    if (g_daemon_mode && id) pending_input_field(o, id->name, val);
    if (is_jobj(val)) {
        JField *sf = obj_get((JObj *)val, ".str");
        if (sf) obj_set(o, id->name, 's', sf->val);
        else obj_set(o, id->name, 'o', val);
    } else {
        obj_set(o, id->name, 'o', val);
    }
}
static int g_probe_cloud;
static void F_SetIntField(void *env, void *obj, JIDToken *id, long v) {
    LOG("SetIntField(%s.%s = %ld)\n", obj ? ((JObj *)obj)->cls : "null", id ? id->name : "?", v);
    if (obj) obj_set((JObj *)obj, id->name, 'i', (void *)v);
}
static long g_last_iterator = 0;   /* 胶水层写入 CandidateList.newIterator 时捕获 */
static void F_SetLongField(void *env, void *obj, JIDToken *id, long v) {
    LOG("SetLongField(%s.%s = %ld)\n", is_jobj(obj) ? ((JObj *)obj)->cls : "null", id ? id->name : "?", v);
    if (id && !strcmp(id->name, "newIterator") && v) {
        g_last_iterator = v;
        if (g_daemon_mode && is_jobj(obj) && strstr(((JObj *)obj)->cls,"CloudEngineResult")) {
            g_cloud_obj=(JObj *)obj;
        } else if (g_daemon_mode) {
            g_local_obj=(JObj *)obj;
            pthread_mutex_lock(&g_cand_mu);
            g_pend_it = v;
            g_pend_known = g_pi_have;
            memcpy(g_pend_input, g_pi_last, sizeof g_pend_input);
            memcpy(g_pend_internal, g_pi_vis, sizeof g_pend_internal);
            g_pi_have = 0;
            g_pi_acc[0] = 0;
            pthread_mutex_unlock(&g_cand_mu);
        }
        printf("*** 捕获 newIterator = %#lx ***\n", (unsigned long)v);
        fflush(stdout);
    }
    if (obj) obj_set((JObj *)obj, id->name, 'l', (void *)v);
}
static void F_SetFloatField(void *env, void *obj, JIDToken *id, double v) {
    LOG("SetFloatField(%s.%s = %f)\n", obj ? ((JObj *)obj)->cls : "null", id ? id->name : "?", v);
    if (obj) obj_set((JObj *)obj, id->name, 'f', (const void *)f2bits((float)v));   /* 值存指针槽，不存地址 */
}
static void F_SetBooleanField(void *env, void *obj, JIDToken *id, long v) {
    LOG("SetBooleanField(%s.%s = %ld)\n", obj ? ((JObj *)obj)->cls : "null", id ? id->name : "?", v);
    if (obj) obj_set((JObj *)obj, id->name, 'z', (void *)v);
}
static void *F_AllocObject(void *env, void *cls) {
    LOG("AllocObject(%s)\n", cls_name(cls));
    return obj_new(cls_name(cls));
}
static void *F_NewObject(void *env, void *cls, void *mid, void *args) {
    const char *cn = cls_name(cls);
    LOG("NewObject(%s)\n", cn);
    if (cn && !strcmp(cn, "java/lang/String") && g_last_bytes) {
        {   /* 新构造的 String：用最近创建的 byte[] 还原文本 */
            JBytes *b = g_last_bytes;
            long n = (b->len > 0 && b->len < (1 << 20)) ? b->len : 0;
            char *str = calloc(1, (size_t)n + 1);
            if (b->data && n > 0) memcpy(str, b->data, (size_t)n);
            JObj *o = obj_new("java/lang/String");
            obj_setf(o, ".str", 's', str, 1);   /* 拷贝缓冲区归 JObj 所有，随对象释放 */
            printf("[newJstring] \"%s\"\n", str);
            fflush(stdout);
            return o;
        }
    }
    return obj_new(cn);
}
static void *F_GetStaticMethodID(void *env, void *cls, const char *name, const char *sig) {
    LOG("GetStaticMethodID(%s, %s, %s)\n", cls_name(cls), name, sig);
    return token_cache(cls, name, sig, 'M');
}
static void *F_GetStaticObjectField(void *env, void *cls, JIDToken *id) {
    LOG("GetStaticObjectField(%s.%s) -> null\n", cls_name(cls), id ? id->name : "?");
    return NULL;
}
static long F_GetStaticIntField(void *env, void *cls, JIDToken *id) {
    LOG("GetStaticIntField(%s.%s) -> 0\n", cls_name(cls), id ? id->name : "?");
    return 0;
}
static void *F_GetObjectRefType(void *env, void *o) { return (void *)1L; }

/* RegisterNatives(env, cls, methods[], n)：把 Java↔Native 映射全部打印出来。
   JNINativeMethod = { const char* name; const char* sig; void* fnPtr; } */
typedef struct { const char *name; const char *sig; void *fn; } JNMethod;
static long F_RegisterNatives(void *env, void *cls, const JNMethod *methods, long n) {
    LOG("RegisterNatives(%s, %ld methods)\n", cls_name(cls), n);
    for (long i = 0; i < n; i++)
        LOG("  [%ld] %s%s <- %p\n", i, methods[i].name, methods[i].sig, methods[i].fn);
    return 0; /* JNI_OK */
}
static void *F_GetDirectBufferAddress(void *env, void *buf) { return NULL; }
static void F_DeleteGlobalRef(void *env, void *o) { reg_pin(o, -1); }
static void F_DeleteLocalRef(void *env, void *o) { }
static void *F_NewLocalRef(void *env, void *o) { return o; }
static void *F_ExceptionOccurred(void *env) { return NULL; }
static void F_ExceptionClear(void *env) { }
static unsigned char F_ExceptionCheck(void *env) { return 0; }
/* 候选由胶水已注册的 JNI listener 推送；字段钩子捕获 iterator 后，
 * onBatchEvent 才是交付完成的通知。不要再注册 native 探针 listener：
 * 每个 listener 都会获得一个独立的、必须归还的 native iterator。
 * 从三种 JNI 调用变体读取 session ID，过滤旧会话回调。 */
static void dispatch_static(JIDToken *id,long sid) {
    if(!g_daemon_mode || !id)return;
    if(!strcmp(id->name,"onBatchEvent") || !strcmp(id->name,"onCandidateListUpdate")) {
        g_callback_sid=sid;probe_listener(0,0,0,0);
    } else if(!strcmp(id->name,"onCloudEngineResult") && g_cloud_obj) {
        JField *f=obj_get(g_cloud_obj,"newIterator");long it=f?(long)f->val:0;
        JField *tf=obj_get(g_cloud_obj,"type");
        JField *vf=obj_get(g_cloud_obj,"version");
        int type=tf?(int)(long)tf->val:0;
        int version=vf?(int)(long)vf->val:0;
        g_cloud_obj=NULL;
        fprintf(stderr, "[daemon] cloud event sid=%ld type=%d version=%d it=%#lx\n",
                sid, type, version, (unsigned long)it);
        if(!it) return;
        if(g_active_sid && sid && sid!=g_active_sid){
            release_event(it);
            return;
        }
        long drop=0;
        pthread_mutex_lock(&g_cand_mu);
        if(g_cloud_qn==CLOUD_QUEUE){
            drop=g_cloud_q[0].it;
            memmove(g_cloud_q,g_cloud_q+1,sizeof g_cloud_q[0]*(CLOUD_QUEUE-1));
            g_cloud_qn--;
        }
        CloudEvent *ce=&g_cloud_q[g_cloud_qn++];
        ce->it=it;ce->sid=sid;ce->type=type;ce->version=version;
        copy_last_input(ce->input, sizeof ce->input);
        pthread_mutex_unlock(&g_cand_mu);
        if(drop) release_event(drop);
        if(gwt_embedded) gwt_cloud_event();
    }
}
static int static_has_session(JIDToken *id) {
    return id && (!strcmp(id->name,"onBatchEvent") || !strcmp(id->name,"onCandidateListUpdate") || !strcmp(id->name,"onCloudEngineResult"));
}
static void F_CallStaticVoidMethod(void *env,void *cls,JIDToken *id,...) {
    if(!static_has_session(id))return;
    va_list ap;va_start(ap,id);long sid=va_arg(ap,long);
    void *events=va_arg(ap,void*);va_end(ap);
    if(!strcmp(id->name,"onBatchEvent"))capture_syllables(sid,events);
    dispatch_static(id,sid);
}
static void F_CallStaticVoidMethodV(void *env,void *cls,JIDToken *id,va_list ap) {
    if(!static_has_session(id))return;
    va_list copy;va_copy(copy,ap);long sid=va_arg(copy,long);
    void *events=va_arg(copy,void*);va_end(copy);
    if(!strcmp(id->name,"onBatchEvent"))capture_syllables(sid,events);
    dispatch_static(id,sid);
}
static void F_CallStaticVoidMethodA(void *env,void *cls,JIDToken *id,const jvalue *args) {
    if(!static_has_session(id))return;
    if(args&&!strcmp(id->name,"onBatchEvent"))capture_syllables(args[0].j,args[1].l);
    dispatch_static(id,args?args[0].j:0);
}
#include "cos_download.h"
/* 引擎只用了 onClientCosAPI 这一个静态 int 方法（libwxhld_jni.so 的
 * on_client_cos_async_upload → CallStaticIntMethod(onClientCosAPI, param, 1)）；
 * 其余名字按既有约定返回 0。 */
static long F_CallStaticIntMethod(void *env,void *cls,JIDToken *id,...) {
    if(!id || strcmp(id->name,"onClientCosAPI"))return 0;
    va_list ap;va_start(ap,id);JObj *o=va_arg(ap,JObj *);int d=va_arg(ap,int);va_end(ap);
    return cos_request(id,o,d);
}
static long F_CallStaticIntMethodV(void *env,void *cls,JIDToken *id,va_list ap) {
    if(!id || strcmp(id->name,"onClientCosAPI"))return 0;
    va_list copy;va_copy(copy,ap);JObj *o=va_arg(copy,JObj *);int d=va_arg(copy,int);va_end(copy);
    return cos_request(id,o,d);
}
static long F_CallStaticIntMethodA(void *env,void *cls,JIDToken *id,const jvalue *args) {
    if(!id || strcmp(id->name,"onClientCosAPI"))return 0;
    return args?cos_request(id,args[0].l,args[1].z):-1;
}
/* 伪 JavaVM：JNI_OnLoad 会调 GetEnv（槽 6，双重间接同 JNIEnv） */
static void *g_env;            /* 前向声明：定义在 env 布表区 */
static void tab_v(int i, void *fn);
static void *vmtab[32];
static void *vmptr;
/* 必须返回与 JNI_OnLoad 相同的 VM：引擎 env_stat 后台任务会用它 GetEnv */
static long F_GetJavaVM(void *env, void **vm) { LOG("GetJavaVM\n"); *vm = &vmptr; return 0; }
static long V_GetEnv(void *vm, void **penv, long version) {
    LOG("JavaVM->GetEnv(%#lx)\n", version);
    *penv = g_env;
    return 0; /* JNI_OK */
}
static long V_AttachCurrentThread(void *vm, void **penv, void *args) {
    LOG("AttachCurrentThread\n");
    *penv = g_env;
    return 0;
}
static long V_DetachCurrentThread(void *vm) { return 0; }
static long V_DestroyJavaVM(void *vm) { return 0; }
/* 按函数名取 JNI 函数表槽位 */
#define ENV_SLOT(name) (offsetof(struct JNINativeInterface, name) / sizeof(void *))
#define VM_SLOT(name) (offsetof(struct JNIInvokeInterface, name) / sizeof(void *))
static void build_vm(void) {
    for (int i = 0; i < 32; i++) vmtab[i] = (void *)stub_default;
    tab_v(VM_SLOT(DestroyJavaVM), V_DestroyJavaVM);
    tab_v(VM_SLOT(AttachCurrentThread), V_AttachCurrentThread);
    tab_v(VM_SLOT(DetachCurrentThread), V_DetachCurrentThread);
    tab_v(VM_SLOT(GetEnv), V_GetEnv);
    tab_v(VM_SLOT(AttachCurrentThreadAsDaemon), V_AttachCurrentThread);
    vmptr = vmtab;
}
typedef long (*onload_fn)(void *vm, void *reserved);
static void tab_v(int i, void *fn) { if (i >= 0 && i < 32) vmtab[i] = fn; }
static long F_GetArrayLength(void *env, void *arr) {
    long n = 0;
    if (arr) {
        if (((JBytes *)arr)->magic == JB_MAGIC) n = ((JBytes *)arr)->len;   /* byte[] */
        else n = ((JArr *)arr)->len;                                        /* 对象数组 */
    }
    LOG("GetArrayLength -> %ld\n", n);
    return n;
}
static void *F_NewObjectArray(void *env, long len, void *cls, void *init) {
    LOG("NewObjectArray(%ld, %s)\n", len, cls_name(cls));
    JArr *a = malloc(sizeof(JArr));
    if (!a) return NULL;
    a->len = (int)len;
    a->elem = calloc(len > 0 ? len : 1, sizeof(void *));
    if (!a->elem) { free(a); return NULL; }
    reg_add(a, R_JARR);
    return a;
}
static void F_SetObjectArrayElement(void *env, void *arr, long idx, void *v) {
    LOG("SetObjectArrayElement[%ld]\n", idx);
    JArr *a = arr;
    if (a && idx >= 0 && idx < a->len) a->elem[idx] = v;
}
static void dump_obj(JObj *o) {
    if (!o) { printf("    <null>\n"); return; }
    printf("    %s {\n", o->cls);
    for (int i = 0; i < o->n; i++) {
        if (o->f[i].name[0] == '.') continue;
        if (o->f[i].type == 's') printf("      %s = \"%s\"\n", o->f[i].name, (const char *)o->f[i].val);
        else if (o->f[i].type == 'i' || o->f[i].type == 'l' || o->f[i].type == 'z')
            printf("      %s = %ld\n", o->f[i].name, (long)o->f[i].val);
        else if (o->f[i].type == 'f') { long b = (long)o->f[i].val; float fv; memcpy(&fv, &b, sizeof fv); printf("      %s = %f\n", o->f[i].name, fv); }
        else if (is_jobj((void *)o->f[i].val)) {
            JObj *sv = (JObj *)o->f[i].val;
            JField *sf = obj_get(sv, ".str");
            if (sf) printf("      %s = \"%s\"\n", o->f[i].name, (const char *)sf->val);
            else {
                printf("      %s = obj@%p n=%d cls=%p fields:", o->f[i].name, (void *)sv, sv->n, (void *)sv->cls);
                for (int k = 0; k < sv->n; k++)
                    printf(" [%s:%c=%p]", sv->f[k].name ? sv->f[k].name : "?", sv->f[k].type, (void *)sv->f[k].val);
                printf("\n");
            }
        } else printf("      %s = %p\n", o->f[i].name, o->f[i].val);
    }
    printf("    }\n");
}
static void *F_GetObjectArrayElement(void *env, void *arr, long idx) {
    JArr *a = arr;
    LOG("GetObjectArrayElement[%ld/%d]\n", idx, a ? a->len : -1);
    return (a && idx >= 0 && idx < a->len) ? a->elem[idx] : NULL;
}
static void *F_GetObjectClass(void *env, void *o) {
    LOG("GetObjectClass(%p, isjobj=%d)\n", o, is_jobj(o));
    if (!o) return NULL;
    JObj *jo = (JObj *)o;
    void *r = F_FindClass(env, jo->cls);
    LOG("  -> %p\n", r);
    return r;
}
static long F_GetVersion(void *env) { return 0x00010006; /* JNI 1.6 */ }
static long F_EnsureLocalCapacity(void *env, long n) { return 0; }
static long F_PushLocalFrame(void *env, long n) { return 0; }
static void *F_PopLocalFrame(void *env, void *r) { return r; }

/* 字节数组：引擎配置可能传 dict 文件内容 */
static void *F_NewByteArray(void *env, long len) {
    LOG("NewByteArray(%ld)\n", len);
    JBytes *b = malloc(sizeof(JBytes));
    if (!b) return NULL;
    b->magic = JB_MAGIC; b->len = len;
    b->data = len > 0 ? calloc(1, len) : NULL;
    if (len > 0 && !b->data) { free(b); return NULL; }
    g_last_bytes = b;
    reg_add(b, R_JBYTES);
    return b;
}
static void F_SetByteArrayRegion(void *env, void *arr, long start, long len, const void *buf) {
    JBytes *b = (JBytes *)arr;
    LOG("SetByteArrayRegion(start=%ld, len=%ld)\n", start, len);
    if (!b || !b->data || !buf || start < 0 || len < 0 || start + len > b->len) return;
    memcpy(b->data + start, buf, (size_t)len);
}
static void *F_GetByteArrayElements(void *env, void *arr, unsigned char *isCopy) {
    JBytes *b = arr;
    LOG("GetByteArrayElements(%ld bytes)\n", b ? b->len : -1);
    if (isCopy) *isCopy = 0;
    return b ? b->data : NULL;
}
static void F_ReleaseByteArrayElements(void *env, void *arr, void *e, long mode) { }

/* 布表：JNI env 是双重间接（env → 表指针 → 表），g_env 必须指向表指针 */
static void *envtab[ENV_SLOTS];
static void *envptr;
static void *g_env = &envptr;

static void tab(int i, void *fn) { if (i >= 0 && i < ENV_SLOTS) envtab[i] = fn; }

static void build_env(void) {
    for (int i = 0; i < ENV_SLOTS; i++) envtab[i] = (void *)stub_default;
    envptr = envtab;
    tab(ENV_SLOT(GetVersion), F_GetVersion);
    tab(ENV_SLOT(FindClass), F_FindClass);
    tab(ENV_SLOT(ExceptionOccurred), F_ExceptionOccurred);
    tab(ENV_SLOT(ExceptionClear), F_ExceptionClear);
    tab(ENV_SLOT(ExceptionCheck), F_ExceptionCheck);
    tab(ENV_SLOT(PushLocalFrame), F_PushLocalFrame);
    tab(ENV_SLOT(PopLocalFrame), F_PopLocalFrame);
    tab(ENV_SLOT(NewGlobalRef), F_NewGlobalRef);
    tab(ENV_SLOT(DeleteGlobalRef), F_DeleteGlobalRef);
    tab(ENV_SLOT(DeleteLocalRef), F_DeleteLocalRef);
    tab(ENV_SLOT(NewLocalRef), F_NewLocalRef);
    tab(ENV_SLOT(EnsureLocalCapacity), F_EnsureLocalCapacity);
    tab(ENV_SLOT(AllocObject), F_AllocObject);
    /* NewObject 和无参数 getter 可共用实现；Map.get 的三种调用分别读取参数。 */
    tab(ENV_SLOT(NewObject), F_NewObject);
    tab(ENV_SLOT(NewObjectV), F_NewObject);
    tab(ENV_SLOT(NewObjectA), F_NewObject);
    tab(ENV_SLOT(GetObjectClass), F_GetObjectClass);
    tab(ENV_SLOT(GetMethodID), F_GetMethodID);
    tab(ENV_SLOT(CallObjectMethod), F_CallObjectMethod);
    tab(ENV_SLOT(CallObjectMethodV), F_CallObjectMethodV);
    tab(ENV_SLOT(CallObjectMethodA), F_CallObjectMethodA);
    tab(ENV_SLOT(CallBooleanMethod), F_CallBooleanMethod);
    tab(ENV_SLOT(CallBooleanMethodV), F_CallBooleanMethod);
    tab(ENV_SLOT(CallBooleanMethodA), F_CallBooleanMethod);
    tab(ENV_SLOT(CallIntMethod), F_CallIntMethod);
    tab(ENV_SLOT(CallIntMethodV), F_CallIntMethod);
    tab(ENV_SLOT(CallIntMethodA), F_CallIntMethod);
    tab(ENV_SLOT(CallVoidMethod), F_CallVoidMethod);
    tab(ENV_SLOT(CallVoidMethodV), F_CallVoidMethod);
    tab(ENV_SLOT(CallVoidMethodA), F_CallVoidMethod);
    tab(ENV_SLOT(GetFieldID), F_GetFieldID);
    tab(ENV_SLOT(GetObjectField), F_GetObjectField);
    tab(ENV_SLOT(GetBooleanField), F_GetBooleanField);
    tab(ENV_SLOT(GetIntField), F_GetIntField);
    tab(ENV_SLOT(GetLongField), F_GetLongField);
    tab(ENV_SLOT(GetFloatField), F_GetFloatField);
    tab(ENV_SLOT(SetObjectField), F_SetObjectField);
    tab(ENV_SLOT(SetBooleanField), F_SetBooleanField);
    tab(ENV_SLOT(SetIntField), F_SetIntField);
    tab(ENV_SLOT(SetLongField), F_SetLongField);
    tab(ENV_SLOT(SetFloatField), F_SetFloatField);
    tab(ENV_SLOT(GetStaticMethodID), F_GetStaticMethodID);
    tab(ENV_SLOT(CallStaticVoidMethod), F_CallStaticVoidMethod);
    tab(ENV_SLOT(CallStaticVoidMethodV), F_CallStaticVoidMethodV);
    tab(ENV_SLOT(CallStaticVoidMethodA), F_CallStaticVoidMethodA);
    tab(ENV_SLOT(CallStaticIntMethod), F_CallStaticIntMethod);
    tab(ENV_SLOT(CallStaticIntMethodV), F_CallStaticIntMethodV);
    tab(ENV_SLOT(CallStaticIntMethodA), F_CallStaticIntMethodA);
    tab(ENV_SLOT(GetStaticFieldID), F_GetStaticFieldID);
    tab(ENV_SLOT(GetStaticObjectField), F_GetStaticObjectField);
    tab(ENV_SLOT(GetStaticIntField), F_GetStaticIntField);
    tab(ENV_SLOT(NewStringUTF), F_NewStringUTF);
    tab(ENV_SLOT(GetStringUTFChars), F_GetStringUTFChars);
    tab(ENV_SLOT(ReleaseStringUTFChars), F_ReleaseStringUTFChars);
    tab(ENV_SLOT(GetArrayLength), F_GetArrayLength);
    tab(ENV_SLOT(NewObjectArray), F_NewObjectArray);
    tab(ENV_SLOT(GetObjectArrayElement), F_GetObjectArrayElement);
    tab(ENV_SLOT(SetObjectArrayElement), F_SetObjectArrayElement);
    tab(ENV_SLOT(NewByteArray), F_NewByteArray);
    tab(ENV_SLOT(GetByteArrayElements), F_GetByteArrayElements);
    tab(ENV_SLOT(ReleaseByteArrayElements), F_ReleaseByteArrayElements);
    tab(ENV_SLOT(SetByteArrayRegion), F_SetByteArrayRegion);
    tab(ENV_SLOT(RegisterNatives), F_RegisterNatives);
    tab(ENV_SLOT(GetJavaVM), F_GetJavaVM);
    tab(ENV_SLOT(GetDirectBufferAddress), F_GetDirectBufferAddress);
    tab(ENV_SLOT(GetObjectRefType), F_GetObjectRefType);
}

static JObj g_sesscfg;   /* daemon 重建会话复用 */
static JObj g_tac;       /* 最近一次 TextAroundCursor（会话重建后重放） */
static int g_tac_valid, g_tac_reason;
static char g_app_name[256]; /* SessionConfig.app_name 持久缓冲 */
static char g_place_holder[256]; /* SessionConfig.text_place_holder 持久缓冲 */
/* EditorInfo.inputType (mirrors N.a.E1 / N.M0): true on TYPE_CLASS_NUMBER(2),
 * TYPE_CLASS_PHONE(3) or TYPE_CLASS_DATETIME(4) fields. */
static int g_input_type = 0;
static int g_numeric_keyboard = 0;
/* Host UI state (HOST command) mirroring WeType g2/分页 predicates. */
static int g_host_custom_phrase = 0;   /* t.a.u(): custom phrase edit active */
static int g_host_request_ai = 0;      /* ai.h.a.x(): request AI active */
static int g_host_custom_emoji = 0;    /* customemoji.b.a.y(): custom emoji active */
static int g_host_alt_kb = 0;          /* N.C1(t.r): alternative words keyboard */
static int g_host_hardware_kb = 0;     /* hardware.i.b(): hardware keyboard connected */
static int g_host_large_screen = 0;    /* l1.V1(): LARGE layout (landscape/unfoldable) */
static int g_keyboard_type = 0;        /* SessionConfig.keyboard_type: 0 pinyin/QWERTY, 1 T9 */
/* 嵌套配置对象：结构与默认值取自官方 APK 的 com/tencent/wxhld/info/SessionConfig。
 * 真实 app 由 Java 构造函数填好默认值；这里若缺失，胶水层 auto-complete 会给全 0
 * 的空对象——其中 InputAugmenter 的 enable_exchange（相邻字母乱序纠错）等五个
 * 纠错开关默认应为 true，全 0 会导致引擎关闭全部纠错（乱序输入无法纠错）。 */
static JObj g_wubicfg, g_aug, g_lml, g_lpi, g_cml, g_cpi, g_crec, g_ctr, g_crd, g_cec, g_gsi;
static int g_plus_mode = 1, g_smart_spelling = 1, g_spelling_correct = 1, g_emoji = 1, g_kaomoji = 1;
static uint32_t g_fuzzy_flags = 0;
static int g_english_autocorrect = 1, g_association = 1;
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
    const int double_pin_solution = wetype_double_pin_solution(getenv("WETYPE_DOUBLE_PIN"));
    obj_set(&g_aug, "double_pin_solution", 'i', (void *)(long)double_pin_solution);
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

static long g_group_id = 0, g_group_fs = 0, g_group_hv = 0;
static int g_group_seen = 0;

/* i0.Z4：GroupSyncInfo.func_switch 在 Plus 关闭时强制为 0。 */
static void apply_group_sync_config(void) {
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
static int is_special_keyboard_input(void) {
    int cls = g_input_type & 0xF;
    if (cls == 2 || cls == 3 || cls == 4) return 1;
    int variation = g_input_type & 0xFFF;
    return variation == 33 || variation == 129 || variation == 145 ||
           variation == 209 || variation == 225;
}

/* i0.N2 顶层派生字段：enable_user_hot_area_record = P2(currentKeyboard)，
 * safe_mode = !report.E.k0()（release 下等价于 !plus）。 */
static void apply_session_host_flags(void) {
    int hot_area = !g_host_large_screen && !g_host_hardware_kb &&
                   (g_keyboard_type == 0 || g_keyboard_type == 1);
    obj_set(&g_sesscfg, "enable_user_hot_area_record", 'z', (void *)(long)hot_area);
    obj_set(&g_sesscfg, "safe_mode", 'z', (void *)(long)(!g_plus_mode));
}

/* 拼音 Plus 配置：对齐微信 i0.N2 / P4 / R4 / S4。
 * 拼写 Plus 开启时：云输入/云候选/云纠错按子开关启用，本地纠错关闭；
 * 关闭时：云功能关闭，本地纠错由「拼写检查」控制。键盘邻位纠错保持官方默认开启。 */
static void apply_plus_config(void) {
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

/* 辅助输入配置：对齐微信 i0.i5 / N2 / h1（模糊拼音、英文纠错、输入后联想）。 */
static void apply_aux_config(void) {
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

/* ---------- daemon：候选缓存与会话管理 ---------- */
#define MAX_CAND 10000
/* 对齐微信 i0.T1(boolean preFetch)：
 *   hardware.i.b() -> 36；
 *   alternative words keyboard (t.r) 或大屏 T9/双拼/笔画 -> 36；
 *   其余：普通首屏/逐批 10，大屏 16；预取(preFetch=true) 普通 26，大屏 20。 */
static int daemon_batch_size(int pre_fetch) {
    if (g_host_hardware_kb) return 36;
    int large = g_host_large_screen;
    /* 大屏特殊键盘：ChineseT9(1)/Stroke/DoublePinT9/Number 等；Gboard 宿主
     * 只有 26 键拼音(keyboard_type=0)与 9 键 T9(keyboard_type=1)。 */
    int special_kb = g_host_alt_kb || (large && g_keyboard_type == 1);
    if (special_kb) return 36;
    if (pre_fetch) return large ? 20 : 26;
    return large ? 16 : 10;
}
#define FIRST_PAGE_COUNT 10
static char g_ct[MAX_CAND][256];   /* 候选文本 */
static char g_cpinyin[MAX_CAND][256]; /* 候选输入音节串（candidateInfos 里的 syllable） */
static unsigned char *g_cid_buf[MAX_CAND];   /* 候选 id 副本（引擎的 id JBytes 会被回收） */
static JBytes g_cid_obj[MAX_CAND];  /* 包在副本外的 JBytes，select_candidate 用 */
static JBytes *g_cid[MAX_CAND];    /* 指向 g_cid_obj[i]，无 id 则 NULL */
static int g_ccover[MAX_CAND];     /* 候选覆盖的输入字母数（换算后） */
static int g_ckind[MAX_CAND];      /* 候选 kind（DisplayCandidates.dict_kind） */
/* 微信 candidate.d 的字段镜像（C0996a.f / p.b / p.g / M0 依赖）。 */
static long long g_cflag[MAX_CAND];
static int g_cmlt[MAX_CAND];       /* most_likely_type */
static int g_corigin_kind[MAX_CAND];
static int g_csource[MAX_CAND];
static long long g_cscene[MAX_CAND];      /* input_scene */
static long long g_ccloud_ver[MAX_CAND];  /* cloud_service_version */
static int g_cicon_id[MAX_CAND];
static unsigned char g_chas_icon[MAX_CAND];
static int g_cgen_type[MAX_CAND];  /* candidateGenerateType */
static int g_ctype[MAX_CAND];      /* candidateType: 0/1 本地，2/3 云端 */
static unsigned char g_cis_cloud[MAX_CAND];   /* U0: isCloudCandidate */
static unsigned char g_cshow_icon[MAX_CAND];  /* n1: showIconInCandidateView */
static unsigned char g_cconsume[MAX_CAND];    /* Q0: isConsume */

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

static CandCache g_local_cache;
static CandCache g_cloud_cache;
static int g_local_active = 0;
static int g_cloud_active = 0;
static int g_local_cand_type = 0;      /* CandidateList.type（0/1：ProcessInput 本地类型） */
static int g_local_has_more = 0;       /* !hasReachEnd，对应 i0.V */

/* Candidate 标志位（com.tencent.wxhld.info.Candidate$Flag）。 */
#define WF_HIGH_PRIORITY         (1LL << 0)
#define WF_IS_EMOJI              (1LL << 1)
#define WF_IS_WE_CHAT_EMOJI      (1LL << 2)
#define WF_EASTER_EGG            (1LL << 5)
#define WF_PUNCT_RELATED         (1LL << 20)
#define WF_NUM_CALCULATE         (1LL << 21)
#define WF_FORCE_TOP_1           (1LL << 22)
#define WF_IS_WORD_EMOJI         (1LL << 23)
#define WF_CLOUD_INPUT_COMPLETION (1LL << 24)
#define WF_IS_RARE_WORD          (1LL << 14)
#define WF_NORMAL_EMOJI          (1LL << 16)
#define WF_SYMBOL_EMOJI          (1LL << 17)
#define WF_COMPOSE_EMOJI         (1LL << 18)
#define WF_DYNAMIC_EMOJI         (1LL << 19)
#define WF_IS_RECOMMEND_EMOJI    (1LL << 29)
#define WF_EMOJI_PLUS_ITEM       (1LL << 30)

/* C0996a/alternative.a 等价结果状态：云端/本地合并后的 hasMore 与
 * CandidateChangeInfo 列表（云端-only 分支与本地回退分支的 changeInfos 为空）。 */
typedef struct {
    char text[256];
    int has_icon;
    int icon_id;
    int insert_index;
    int remove_index;
} CandChange;
static CandChange g_merge_changes[MAX_CAND];
static int g_merge_changes_n = 0;
static int g_merge_has_more = 0;
static int g_merge_content_type = 0;   /* c0.a=0,b=1,c=2,d=3 */
static int g_merge_from_alternative = 0;
static int g_merge_notify_engine = 0;

/* Y0.a.w() = ime_enable_candidate_source，默认 false：官方默认不显示来源图标。 */
static const int g_candidate_source_enabled = 0;
/* customemoji.b.a.y()：宿主未接入自定义表情模块，按未启用处理。 */
static const int g_custom_emoji_enabled = 0;

static int g_ct_n = 0;
/* Candidate.cover_input_len counts characters in the engine's pending input
 * string, which includes non-letter separators that are part of
 * PendingInputV2 (e.g. a syllable hint turns "ni" into PendingSelectedText
 * "ni'"). The same candidate event carries that exact PendingInput array, so
 * count the ASCII letters in its first `cover` characters to get the number
 * of characters the user actually typed. No position bookkeeping needed. */
static int cover_from_internal(int cover, const char *internal, size_t total_letters) {
    if (cover <= 0) return 0;
    if (!internal || !*internal) {
        if (cover >= (int)total_letters) return (int)total_letters;
        return cover;
    }
    int n = (int)strlen(internal);
    if (cover > n) cover = n;
    int letters = 0;
    for (int i = 0; i < cover; i++) {
        char c = internal[i];
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) letters++;
    }
    if (letters > (int)total_letters) letters = (int)total_letters;
    return letters;
}
static long g_cur_it = 0;          /* 当前 iterator（上一轮取过候选后保留） */

static void cid_copies_clear(void) {
    int limit = g_ct_n;
    if (limit > MAX_CAND) limit = MAX_CAND;
    for (int i = 0; i < limit; i++) {
        if (g_cid_buf[i]) { free(g_cid_buf[i]); g_cid_buf[i] = NULL; }
        g_cid_obj[i].magic = JB_MAGIC;
        g_cid_obj[i].data = NULL;
        g_cid_obj[i].len = 0;
        g_cid[i] = NULL;
    }
}

static void cache_clear(CandCache *c) {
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

static void daemon_reset_input_caches(void) {
    g_local_active = 0;
    g_cloud_active = 0;
    g_local_has_more = 0;
    g_merge_changes_n = 0;
    g_merge_has_more = 0;
    cache_clear(&g_local_cache);
    cache_clear(&g_cloud_cache);
}

/* ---------- 微信候选谓词与 p.b / p.g / M0 / p.l 等价实现 ---------- */
static int cand_m0(const CandCache *c, int i) {
    long long flag = c->flag[i];
    return (flag & WF_IS_EMOJI) || (flag & WF_IS_WE_CHAT_EMOJI);
}
static int cand_z0(const CandCache *c, int i) {
    long long flag = c->flag[i];
    return (flag & WF_IS_EMOJI) && (flag & WF_NORMAL_EMOJI);
}
static int cand_g0(const CandCache *c, int i) {
    return (c->flag[i] & WF_DYNAMIC_EMOJI) != 0;
}
static int cand_d0(int candidate_type) {
    return candidate_type == 0 || candidate_type == 2;
}
static int cand_a0(const CandCache *c, int i, int candidate_type) {
    long long flag = c->flag[i];
    if (cand_d0(candidate_type)) return (flag & WF_IS_EMOJI) && (flag & WF_NORMAL_EMOJI);
    return (flag & WF_IS_EMOJI) && !(flag & WF_IS_WE_CHAT_EMOJI);
}
static int cand_is_hotword(const CandCache *c, int i) {
    return c->kind[i] == 132 || c->most_likely_type[i] == 6;
}
static int cand_is_cloud(const CandCache *c, int i) {
    return c->is_cloud[i] || c->kind[i] == 65533 || c->kind[i] == 65531;
}
/* p.a：生成类型相同，或两者都落在 {0,1}。 */
static int cand_gen_compatible(int a, int b) {
    if (a == b) return 1;
    return (a == 0 || a == 1) && (b == 0 || b == 1);
}
static int cand_icon_compatible(const CandCache *a, int ai, const CandCache *b, int bi) {
    if (!a->has_icon[ai] && !b->has_icon[bi]) return 1;
    if (a->has_icon[ai] != b->has_icon[bi]) return 0;
    return a->icon_id[ai] == b->icon_id[bi];
}
/* p.b：text + CandidateIconInfo(type=6).id。 */
static int cand_pb_equal(const CandCache *a, int ai, const CandCache *b, int bi) {
    return !strcmp(a->txt[ai], b->txt[bi]) &&
           cand_icon_compatible(a, ai, b, bi);
}
/* d.equals：p.b + p.a(candidateGenerateType)。 */
static int cand_equals(const CandCache *a, int ai, const CandCache *b, int bi) {
    return cand_pb_equal(a, ai, b, bi) &&
           cand_gen_compatible(a->gen_type[ai], b->gen_type[bi]);
}
/* p.l：非动态表情/推荐且 candidateGenerateType 为 0/1。 */
static int cand_pl(const CandCache *c, int i) {
    long long flag = c->flag[i];
    if ((flag & WF_DYNAMIC_EMOJI) || (flag & WF_IS_RECOMMEND_EMOJI)) return 0;
    return c->gen_type[i] == 0 || c->gen_type[i] == 1;
}
static int cand_all_consumed(const CandCache *c) {
    if (!c || c->n == 0) return 1;
    for (int i = 0; i < c->n; i++)
        if (!c->is_consume[i]) return 0;
    return 1;
}

/* 用户在 Gboard 长按移除候选时同步维护 i0.t 等价的 mCandidateBlackSet。 */
typedef struct {
    char text[256];
    int has_icon;
    int icon_id;
    int gen_type;
} CandBlackEntry;
static CandBlackEntry g_black_list[256];
static int g_black_n = 0;
static void blacklist_clear(void) { g_black_n = 0; }
static int cand_blacklisted(const CandCache *c, int i) {
    for (int k = 0; k < g_black_n; k++) {
        CandBlackEntry *b = &g_black_list[k];
        if (strcmp(b->text, c->txt[i])) continue;
        if (b->has_icon != (int)c->has_icon[i]) continue;
        if (b->has_icon && b->icon_id != c->icon_id[i]) continue;
        if (!cand_gen_compatible(b->gen_type, c->gen_type[i])) continue;
        return 1;
    }
    return 0;
}
static void blacklist_add_display(int idx) {
    if (idx < 0 || idx >= g_ct_n || g_black_n >= 256) return;
    CandBlackEntry *b = &g_black_list[g_black_n++];
    snprintf(b->text, sizeof b->text, "%s", g_ct[idx]);
    b->has_icon = g_chas_icon[idx];
    b->icon_id = g_cicon_id[idx];
    b->gen_type = g_cgen_type[idx];
}

/* ---------- i0.g2 候选过滤（C0.filterSet / 黑名单 / 动态表情 / 纯数字） ---------- */
static char g_filter_z0_seen[MAX_CAND][256];
static int g_filter_z0_seen_n = 0;
static void cand_filter_begin(void) { g_filter_z0_seen_n = 0; }
static int filter_z0_seen(const char *text) {
    for (int i = 0; i < g_filter_z0_seen_n; i++)
        if (!strcmp(g_filter_z0_seen[i], text)) return 1;
    return 0;
}
static void filter_z0_add(const char *text) {
    if (g_filter_z0_seen_n >= MAX_CAND) return;
    snprintf(g_filter_z0_seen[g_filter_z0_seen_n++],
             sizeof g_filter_z0_seen[0], "%s", text);
}
static int g_last_page_filtered = 0;

/* UTF-8 codepoint decode (returns bytes consumed; invalid byte -> 1). */
static int utf8_decode(const char *s, int len, unsigned *cp) {
    unsigned char c = (unsigned char)s[0];
    if (c < 0x80) { *cp = c; return 1; }
    int n = (c >= 0xF0) ? 4 : (c >= 0xE0) ? 3 : (c >= 0xC0) ? 2 : 1;
    if (n == 1 || n > len) { *cp = c; return 1; }
    unsigned v = c & (0xFF >> (n + 1));
    for (int k = 1; k < n; k++) {
        unsigned char cc = (unsigned char)s[k];
        if ((cc & 0xC0) != 0x80) { *cp = c; return 1; }
        v = (v << 6) | (cc & 0x3F);
    }
    *cp = v;
    return n;
}

/* Java Character.isDigit / TextUtils.isDigitsOnly approximation (Unicode Nd). */
static int cand_cp_is_digit(unsigned cp) {
    static const unsigned ranges[][2] = {
        {0x30,0x39},{0x660,0x669},{0x6F0,0x6F9},{0x7C0,0x7C9},
        {0x966,0x96F},{0x9E6,0x9EF},{0xA66,0xA6F},{0xAE6,0xAEF},
        {0xB66,0xB6F},{0xBE6,0xBEF},{0xC66,0xC6F},{0xCE6,0xCEF},
        {0xD66,0xD6F},{0xDE6,0xDEF},{0xE50,0xE59},{0xED0,0xED9},
        {0xF20,0xF29},{0x1040,0x1049},{0x1090,0x1099},{0x17E0,0x17E9},
        {0x1810,0x1819},{0x1946,0x194F},{0x19D0,0x19D9},{0x1A80,0x1A89},
        {0x1A90,0x1A99},{0x1B50,0x1B59},{0x1BB0,0x1BB9},{0x1C40,0x1C49},
        {0x1C50,0x1C59},{0xA620,0xA629},{0xA8D0,0xA8D9},{0xA900,0xA909},
        {0xA9D0,0xA9D9},{0xA9F0,0xA9F9},{0xAA50,0xAA59},{0xABF0,0xABF9},
        {0xFF10,0xFF19},{0x104A0,0x104A9},{0x1D7CE,0x1D7FF},
    };
    for (size_t k = 0; k < sizeof ranges / sizeof ranges[0]; k++)
        if (cp >= ranges[k][0] && cp <= ranges[k][1]) return 1;
    return 0;
}

static int cand_text_is_digits(const char *s) {
    if (!s || !*s) return 0;
    int len = (int)strlen(s);
    for (int i = 0; i < len;) {
        unsigned cp = 0;
        int n = utf8_decode(s + i, len - i, &cp);
        if (!cand_cp_is_digit(cp)) return 0;
        i += n;
    }
    return 1;
}

/* Z0.a.u0(text, D0): whole-string Paint.hasGlyph, else (D0 false) every
 * grapheme cluster must be displayable. Approximates BreakIterator by keeping
 * combining marks / variation selectors / skin tones / ZWJ sequences together. */
static int cand_grapheme_displayable(const char *s) {
    if (gwt_has_glyph(s)) return 1;
    int len = (int)strlen(s);
    int i = 0;
    while (i < len) {
        int start = i;
        unsigned cp = 0;
        int n = utf8_decode(s + i, len - i, &cp);
        i += n;
        /* Regional indicator pair. */
        if (cp >= 0x1F1E6 && cp <= 0x1F1FF && i < len) {
            unsigned cp2 = 0;
            int n2 = utf8_decode(s + i, len - i, &cp2);
            if (cp2 >= 0x1F1E6 && cp2 <= 0x1F1FF) i += n2;
        }
        for (;;) {
            if (i >= len) break;
            unsigned next = 0;
            int nn = utf8_decode(s + i, len - i, &next);
            int extend = (next == 0xFE0F || next == 0xFE0E ||
                          (next >= 0x0300 && next <= 0x036F) ||
                          (next >= 0x1F3FB && next <= 0x1F3FF) ||
                          (next >= 0xE0020 && next <= 0xE007F));
            if (extend) { i += nn; continue; }
            if (next == 0x200D) {   /* ZWJ joins next codepoint */
                i += nn;
                if (i < len) {
                    unsigned joined = 0;
                    i += utf8_decode(s + i, len - i, &joined);
                }
                continue;
            }
            break;
        }
        char buf[128];
        int clen = i - start;
        if (clen >= (int)sizeof buf) clen = (int)sizeof buf - 1;
        memcpy(buf, s + start, (size_t)clen);
        buf[clen] = 0;
        if (!gwt_has_glyph(buf)) return 0;
    }
    return 1;
}

/* 返回 0 表示该候选被 i0.g2 过滤掉。
 * 已对齐：Paint.hasGlyph（Z0.a.u0，经 NativeEngine.hasGlyph 回调）、
 * C0.filterSet 重复 emoji、黑名单动态表情、N.a.E1() 数字键盘纯数字过滤；
 * 动态表情条件的宿主状态（t.a.u()/ai.h.a.x()/customemoji.b.a.y()）由
 * HOST 命令下发，当前 Gboard 宿主未实现对应界面时保持 false。 */
static int cand_filter_keep(const CandCache *c, int i, int candidate_type) {
    if (!c->txt[i][0]) return 0;
    long long flag = c->flag[i];
    int k0 = (flag & WF_IS_EMOJI) != 0;
    int p0 = (flag & WF_IS_WE_CHAT_EMOJI) != 0;
    int g0 = (flag & WF_DYNAMIC_EMOJI) != 0;
    int z0 = k0 && (flag & WF_NORMAL_EMOJI) != 0;
    int a0 = cand_a0(c, i, candidate_type);
    int d0 = cand_d0(candidate_type);
    int cond1 = 0;
    if (a0) {
        int displayable = d0 ? gwt_has_glyph(c->txt[i])
                             : cand_grapheme_displayable(c->txt[i]);
        if (!displayable) {
            cond1 = 1;
            fprintf(stderr, "[daemon] g2 filter glyph text=\"%s\" type=%d\n",
                    c->txt[i], candidate_type);
        }
    }
    /* i0.g2: g0 && (blacklist || customPhrase || requestAi ||
     * (!c0 && !u && customEmoji))。c0/u 为动态表情候选的
     * isCustomSameDynamicStickerEmoji / fakeStickerCandidate 标志；本宿主
     * 不生成微信定制表情候选，按 false 处理。 */
    int c0 = 0;   /* d.c0() */
    int u = 0;    /* d.u() */
    int cond2 = g0 && (cand_blacklisted(c, i) || g_host_custom_phrase ||
                       g_host_request_ai ||
                       (!c0 && !u && g_host_custom_emoji));
    (void)p0; (void)g_custom_emoji_enabled;
    int cond3 = g_numeric_keyboard && !cand_text_is_digits(c->txt[i]);
    int cond4 = (candidate_type == 1 || candidate_type == 3) && z0 &&
                filter_z0_seen(c->txt[i]);
    if (cond1 || cond2 || cond3 || cond4) return 0;
    if ((candidate_type == 1 || candidate_type == 3) && z0)
        filter_z0_add(c->txt[i]);
    return 1;
}

/* ---------- 字段提取 ---------- */
static void cand_icon_info(JObj *o, int *has_icon, int *icon_id) {
    *has_icon = 0;
    *icon_id = 0;
    JField *f = o ? obj_get(o, "candidateInfos") : NULL;
    if (!f || f->type != 'o' || !f->val || is_jobj(f->val)) return;
    JArr *arr = (JArr *)f->val;
    if (!arr->elem || arr->len <= 0 || arr->len > 64) return;
    for (int i = 0; i < arr->len; i++) {
        JObj *info = (JObj *)arr->elem[i];
        if (!info || !is_jobj(info) || !info->cls) continue;
        if (!strstr(info->cls, "CandidateIconInfo")) continue;
        *has_icon = 1;
        *icon_id = obj_int_field(info, "id", 0);
        return;
    }
}

/* 把一页引擎候选复制进独立缓存（微信 Candidate -> candidate.d + g2 过滤）。 */
static int cache_append_page(CandCache *c, JArr *a, size_t total_letters,
                             int max_cand, int candidate_type, int clamp_cover_all) {
    if (!c || !a) return 0;
    int kept = 0;
    g_last_page_filtered = 0;
    for (int i = 0; i < a->len && c->n < max_cand; i++) {
        JObj *o = (JObj *)a->elem[i];
        const char *t = cand_text(o);
        if (!t || !*t) { g_last_page_filtered++; continue; }
        int idx = c->n;
        snprintf(c->txt[idx], sizeof c->txt[0], "%s", t);
        c->flag[idx] = obj_long_field(o, "flag", 0);
        c->most_likely_type[idx] = obj_int_field(o, "most_likely_type", 0);
        c->origin_kind[idx] = obj_int_field(o, "origin_kind_if_from_user_dict", 0);
        c->source[idx] = obj_int_field(o, "source", 0);
        c->input_scene[idx] = obj_long_field(o, "input_scene", 0);
        c->cloud_service_version[idx] = obj_long_field(o, "cloud_service_version", 0);
        JField *ck = obj_get(o, "kind");
        c->kind[idx] = (ck && (ck->type == 'i' || ck->type == 'l')) ? (int)(long)ck->val : 0;
        int has_icon = 0, icon_id = 0;
        cand_icon_info(o, &has_icon, &icon_id);
        c->has_icon[idx] = (unsigned char)has_icon;
        c->icon_id[idx] = icon_id;
        c->gen_type[idx] = 0;                 /* d.J.e: S0(0) */
        c->candidate_type[idx] = candidate_type;
        /* p.g(c)：isCloudCandidate（引擎 h 字段，默认 false）|| kind 65533/65531；
         * OnCloudEngineResult 对云端结果同样以 p.g 设置 U0。 */
        c->is_cloud[idx] = (c->kind[idx] == 65533 || c->kind[idx] == 65531) ? 1 : 0;
        c->show_icon[idx] = 0;
        c->is_consume[idx] = 0;
        JField *cf = obj_get(o, "cover_input_len");
        int internal_cover = (cf && cf->type == 'i') ? (int)(long)cf->val : 0;
        c->cover[idx] = cover_from_internal(internal_cover, g_fetch_internal, total_letters);
        if (clamp_cover_all &&
            (c->cover[idx] <= 0 || (size_t)c->cover[idx] > total_letters))
            c->cover[idx] = (int)total_letters;
        c->pinyin[idx][0] = 0;
        cand_pinyin(o, c->pinyin[idx], sizeof c->pinyin[0]);
        /* 过滤在字段填充之后进行，按 i0.g2 语义不保留不支持的候选。 */
        if (!cand_filter_keep(c, idx, candidate_type)) {
            g_last_page_filtered++;
            c->txt[idx][0] = 0;
            continue;
        }
        JField *idf = obj_get(o, "id");
        JBytes *idb = (idf && idf->type == 'o' && idf->val &&
                       ((JBytes *)idf->val)->magic == JB_MAGIC) ? (JBytes *)idf->val : NULL;
        c->id_buf[idx] = NULL;
        c->id[idx] = NULL;
        c->id_obj[idx].magic = JB_MAGIC;
        c->id_obj[idx].data = NULL;
        c->id_obj[idx].len = 0;
        if (idb && idb->len > 0 && idb->len <= (1L << 20) &&
            (c->id_buf[idx] = malloc(idb->len)) != NULL) {
            memcpy(c->id_buf[idx], idb->data, (size_t)idb->len);
            c->id_obj[idx].data = c->id_buf[idx];
            c->id_obj[idx].len = idb->len;
            c->id[idx] = &c->id_obj[idx];
        }
        c->n++;
        kept++;
    }
    return kept;
}

static void cache_from_display(CandCache *c) {
    cache_clear(c);
    for (int i = 0; i < g_ct_n && i < MAX_CAND; i++) {
        snprintf(c->txt[i], sizeof c->txt[0], "%s", g_ct[i]);
        snprintf(c->pinyin[i], sizeof c->pinyin[0], "%s", g_cpinyin[i]);
        c->cover[i] = g_ccover[i];
        c->kind[i] = g_ckind[i];
        c->flag[i] = g_cflag[i];
        c->most_likely_type[i] = g_cmlt[i];
        c->origin_kind[i] = g_corigin_kind[i];
        c->source[i] = g_csource[i];
        c->input_scene[i] = g_cscene[i];
        c->cloud_service_version[i] = g_ccloud_ver[i];
        c->icon_id[i] = g_cicon_id[i];
        c->has_icon[i] = g_chas_icon[i];
        c->gen_type[i] = g_cgen_type[i];
        c->candidate_type[i] = g_ctype[i];
        c->is_cloud[i] = g_cis_cloud[i];
        c->show_icon[i] = g_cshow_icon[i];
        c->is_consume[i] = g_cconsume[i];
        if (g_cid[i] && g_cid[i]->data && g_cid[i]->len > 0 &&
            (c->id_buf[i] = malloc((size_t)g_cid[i]->len)) != NULL) {
            memcpy(c->id_buf[i], g_cid[i]->data, (size_t)g_cid[i]->len);
            c->id_obj[i].magic = JB_MAGIC;
            c->id_obj[i].data = c->id_buf[i];
            c->id_obj[i].len = g_cid[i]->len;
            c->id[i] = &c->id_obj[i];
        }
    }
    c->n = g_ct_n;
}

static void display_append_from_cache(const CandCache *c, int i) {
    if (!c || i < 0 || i >= c->n || g_ct_n >= MAX_CAND) return;
    int idx = g_ct_n;
    snprintf(g_ct[idx], sizeof g_ct[0], "%s", c->txt[i]);
    if (c->id_buf[i] && c->id_obj[i].len > 0 &&
        (g_cid_buf[idx] = malloc((size_t)c->id_obj[i].len)) != NULL) {
        memcpy(g_cid_buf[idx], c->id_buf[i], (size_t)c->id_obj[i].len);
        g_cid_obj[idx].magic = JB_MAGIC;
        g_cid_obj[idx].data = g_cid_buf[idx];
        g_cid_obj[idx].len = c->id_obj[i].len;
        g_cid[idx] = &g_cid_obj[idx];
    }
    g_ccover[idx] = c->cover[i];
    g_ckind[idx] = c->kind[i];
    g_cflag[idx] = c->flag[i];
    g_cmlt[idx] = c->most_likely_type[i];
    g_corigin_kind[idx] = c->origin_kind[i];
    g_csource[idx] = c->source[i];
    g_cscene[idx] = c->input_scene[i];
    g_ccloud_ver[idx] = c->cloud_service_version[i];
    g_cicon_id[idx] = c->icon_id[i];
    g_chas_icon[idx] = c->has_icon[i];
    g_cgen_type[idx] = c->gen_type[i];
    g_ctype[idx] = c->candidate_type[i];
    g_cis_cloud[idx] = c->is_cloud[i];
    g_cshow_icon[idx] = c->show_icon[i];
    g_cconsume[idx] = c->is_consume[i];
    snprintf(g_cpinyin[idx], sizeof g_cpinyin[0], "%s", c->pinyin[i]);
    g_ct_n++;
}

static void display_set_from_cache(const CandCache *c) {
    cid_copies_clear();
    g_ct_n = 0;
    for (int i = 0; c && i < c->n; i++) display_append_from_cache(c, i);
    if (g_ct_n == 0) g_cpinyin[0][0] = 0;
}

/* 按 d.equals（text + candidateGenerateType + icon id）判重，对应
 * i0.fetchMoreCandidateList 用 HashSet(mCloudCandidateList) 过滤新增项。 */
static int display_has_equal(const CandCache *c, int i) {
    for (int j = 0; j < g_ct_n; j++) {
        if (strcmp(c->txt[i], g_ct[j])) continue;
        if (c->has_icon[i] != g_chas_icon[j]) continue;
        if (c->has_icon[i] && c->icon_id[i] != g_cicon_id[j]) continue;
        if (!cand_gen_compatible(c->gen_type[i], g_cgen_type[j])) continue;
        return 1;
    }
    return 0;
}

/* C0996a.f 的精确可达分支（4.0.2 bytecode）：
 *   1) cloud 全 consume / local 为空时提前返回；
 *   2) contentType != ProcessInput(1)/MostLikely(2) 直接返回 local；
 *   3) ProcessInput/MostLikely 走 cloud-only 分支，逐项设置
 *      showIconInCandidateView = p.g(c) && Y0.a.w() && !c.m0()；
 *      `new ArrayList(cloud)` 保留云端原始顺序/重复项（不再按文本擅自去重）。
 * 4.0.2 中 C0996a.f 的本地/云端复杂合并与 filterList 分支在
 * contentType 判断之后不可达（b/c 直接 break 到 cloud-only），这里保留
 * alternative.a 的 hasMore/changeInfos 状态，供后续若引擎给出其他
 * contentType 时沿用同一状态结构。 */
static int daemon_merge_cloud_input(int content_type, int has_more,
                                    int from_alternative, int notify_engine) {
    g_merge_changes_n = 0;
    g_merge_has_more = has_more;
    g_merge_content_type = content_type;
    g_merge_from_alternative = from_alternative;
    g_merge_notify_engine = notify_engine;
    const CandCache *L = &g_local_cache;
    const CandCache *C = &g_cloud_cache;
    if (!g_cloud_active || C->n == 0) {
        display_set_from_cache(L);
        fprintf(stderr, "[daemon] cloud merge ctype=%d local=%d cloud=0 out=%d hasMore=%d branch=cloud_empty\n",
                content_type, L->n, g_ct_n, has_more);
        return 0;
    }
    int cloud_consumed = cand_all_consumed(C);
    int local_empty = L->n == 0;
    if (cloud_consumed || local_empty) {
        if (cloud_consumed && local_empty) {
            cid_copies_clear();
            g_ct_n = 0;
            g_cpinyin[0][0] = 0;
            fprintf(stderr, "[daemon] cloud merge ctype=%d local=0 cloud=%d out=0 hasMore=%d branch=consumed_both\n",
                    content_type, C->n, has_more);
            return 1;
        }
        if (cloud_consumed) {
            display_set_from_cache(L);
            fprintf(stderr, "[daemon] cloud merge ctype=%d local=%d cloud=%d out=%d hasMore=%d branch=cloud_consumed\n",
                    content_type, L->n, C->n, g_ct_n, has_more);
            return 1;
        }
        if (!local_empty) {
            cid_copies_clear();
            g_ct_n = 0;
            g_cpinyin[0][0] = 0;
            fprintf(stderr, "[daemon] cloud merge ctype=%d local=%d cloud=%d out=0 hasMore=%d branch=empty\n",
                    content_type, L->n, C->n, has_more);
            return 1;
        }
    }
    if (content_type != 2 /* c0.c MostLikely */ &&
        content_type != 1 /* c0.b ProcessInput */) {
        display_set_from_cache(L);
        fprintf(stderr, "[daemon] cloud merge ctype=%d local=%d cloud=%d out=%d hasMore=%d branch=local_passthrough\n",
                content_type, L->n, C->n, g_ct_n, has_more);
        return 1;
    }
    /* cloud-only 分支（含 content_type==1/2） */
    cid_copies_clear();
    g_ct_n = 0;
    g_cpinyin[0][0] = 0;
    int show_icon_count = 0;
    for (int i = 0; i < C->n; i++) {
        int show = cand_is_cloud(C, i) && g_candidate_source_enabled &&
                   !cand_m0(C, i);
        ((CandCache *)C)->show_icon[i] = (unsigned char)(show ? 1 : 0);
        if (show) show_icon_count++;
        display_append_from_cache(C, i);
    }
    if (L->n > 0 && L->pinyin[0][0])
        snprintf(g_cpinyin[0], sizeof g_cpinyin[0], "%s", L->pinyin[0]);
    else if (!g_cpinyin[0][0] && g_ct_n > 0)
        word_syllables(g_ct[0], g_cpinyin[0], sizeof g_cpinyin[0]);
    /* f(..., notifyEngine) 在 b/c 分支回调 i0.p3 / i0.J5；bridge 没有独立
     * 的云端候选监听器，云端结果本身由 CI 的回复刷新，故此处只记录状态。 */
    if (notify_engine && g_ct_n > 0)
        fprintf(stderr, "[daemon] cloud merge notify engine ctype=%d n=%d\n",
                content_type, g_ct_n);
    fprintf(stderr,
            "[daemon] cloud merge ctype=%d local=%d cloud=%d out=%d changes=%d "
            "hasMore=%d showIcon=%d cloud_consumed=%d local_empty=%d branch=cloud_only\n",
            content_type, L->n, C->n, g_ct_n, g_merge_changes_n, has_more,
            show_icon_count, cloud_consumed, local_empty);
    return 1;
}

/* 引擎每次最多返回 10 个；连续分批读取并缓存 text+id 供 SEL。
 * text/id 拷贝到自有缓冲后，本轮 candidate 对象立即释放（它们是
 * candidate_get_n 返回给调用方的，引擎不再持有；宽限期回收只兜底）。 */
static int daemon_candidate_max(void) {
    static int max_cand = -1;
    if (max_cand < 0) {
        const char *e = getenv("WETYPE_MAX_CAND");
        long v = e ? atol(e) : MAX_CAND;
        if (v < 32) v = 32;
        if (v > MAX_CAND) v = MAX_CAND;
        max_cand = (int)v;
    }
    return max_cand;
}

/* 把一页候选（最多 32 个）追加到 g_ct/g_cid 缓存。 */
static void daemon_copy_cand_page(JArr *a, size_t total_letters, int max_cand) {
    if (!a) return;
    for (int i = 0; i < a->len && g_ct_n < max_cand; i++) {
            JObj *c = (JObj *)a->elem[i];
            const char *t = cand_text(c);
            if (!t || !*t) continue;
            snprintf(g_ct[g_ct_n], sizeof g_ct[0], "%s", t);
            JField *idf = obj_get(c, "id");
            JBytes *idb = (idf && idf->type == 'o' && idf->val &&
                           ((JBytes *)idf->val)->magic == JB_MAGIC) ? (JBytes *)idf->val : NULL;
            if (idb && idb->len > 0 && idb->len <= (1L << 20) &&
                (g_cid_buf[g_ct_n] = malloc(idb->len)) != NULL) {
                memcpy(g_cid_buf[g_ct_n], idb->data, (size_t)idb->len);
                g_cid_obj[g_ct_n].data = g_cid_buf[g_ct_n];
                g_cid_obj[g_ct_n].len = idb->len;
                g_cid[g_ct_n] = &g_cid_obj[g_ct_n];
            }
            JField *cf = obj_get(c, "cover_input_len");
            int internal_cover = (cf && cf->type == 'i') ? (int)(long)cf->val : 0;
            g_ccover[g_ct_n] = cover_from_internal(internal_cover, g_fetch_internal, total_letters);
            JField *ck = obj_get(c, "kind");
            g_ckind[g_ct_n] = (ck && (ck->type == 'i' || ck->type == 'l')) ? (int)(long)ck->val : 0;
            cand_pinyin(c, g_cpinyin[g_ct_n], sizeof g_cpinyin[0]);
            if (g_ct_n == 0) {
                static int dumped_first = 0;
                if (!dumped_first) { dumped_first = 1; dump_obj(c); }
            }
            g_ct_n++;
    }
}

/* 宽限期释放已读取的候选页对象；跨页指针复用则交给 GC。 */
static void daemon_release_cand_pages(JArr **batches, int nb) {
    if (nb <= 0) return;
    static void *seen[MAX_CAND + MAX_CAND / 10];
    int ns = 0, dup = 0;
    for (int b = 0; b < nb && !dup; b++) {
        JArr *a = batches[b];
        for (int k = 0; k <= a->len; k++) {
            void *p = k == a->len ? (void *)a : a->elem[k];
            for (int j = 0; j < ns; j++) if (seen[j] == p) { dup = 1; break; }
            if (dup) break;
            if (ns < (int)(sizeof seen / sizeof seen[0])) seen[ns++] = p;
        }
    }
    if (!dup) {
        for (int b = 0; b < nb; b++) {
            JArr *a = batches[b];
            for (int i = 0; i < a->len; i++) {
                JObj *c = (JObj *)a->elem[i];
                if (!is_jobj(c)) continue;
                JField *idf = obj_get(c, "id");
                if (idf && idf->type == 'o' && idf->val) reg_release((void *)idf->val);
                reg_release(c);
            }
            reg_release(a);
        }
    } else {
        fprintf(stderr, "[daemon] candidate objects reused across pages; deferring to GC\n");
    }
}

static void apply_pending_pinyin(char (*pinyin)[256], int n, const char *first_text) {
    if (n <= 0) return;
    char pend[512];
    pthread_mutex_lock(&g_syll_mu);
    snprintf(pend, sizeof pend, "%s", g_pending_input);
    pthread_mutex_unlock(&g_syll_mu);
    int used_pending = 0;
    if (pend[0]) {
        char plain[512];
        size_t pn = 0;
        for (char *q = pend; *q && pn + 1 < sizeof plain; q++) {
            char c = *q;
            if (c >= 'a' && c <= 'z') plain[pn++] = c;
            else if (c >= 'A' && c <= 'Z') plain[pn++] = (char)(c + 32);
        }
        plain[pn] = 0;
        if (!g_last_input[0] || !strcmp(plain, g_last_input)) {
            char clean[512];
            size_t cn = 0;
            int sep = 0;
            for (const unsigned char *q = (const unsigned char *)pend; *q; q++) {
                if (*q >= 0x80) continue;
                if ((*q >= 'a' && *q <= 'z') || (*q >= 'A' && *q <= 'Z')) {
                    if (sep && cn && cn + 1 < sizeof clean) clean[cn++] = ' ';
                    sep = 0;
                    if (cn + 1 < sizeof clean) clean[cn++] = (char)*q;
                } else {
                    sep = 1;
                }
            }
            clean[cn] = 0;
            if (cn) {
                snprintf(pinyin[0], 256, "%s", clean);
                used_pending = 1;
            }
        }
    }
    if (!used_pending && !pinyin[0][0] && first_text)
        word_syllables(first_text, pinyin[0], 256);
}

/* 引擎每次最多返回 32 个；连续分批读取并缓存 text+id 供 SEL。
 * first_page=1 时只取一页并保留 iterator，让引擎在云端结果到达时仍有
 * local prefix 可合并；剩余候选由 MORE 命令在云合并完成后续取。
 * first_page=0 时取满（非逐键主路径，如删除/音节/分词刷新）。
 * use_local=1：主输入缓存到 g_local_cache，再按合并结果刷新展示列表；
 * use_local=0：联想/关联等直接写展示列表（保持原路径）。 */
static int daemon_fetch_cands_ex(void *sym_cg, void *sym_dci, long it,
                                 size_t total_letters, int first_page, int use_local) {
    int max_cand = daemon_candidate_max();
    if (use_local) {
        daemon_reset_input_caches();
        g_local_active = 1;
    } else {
        daemon_reset_input_caches();
        cid_copies_clear();
        g_ct_n = 0;
        g_cpinyin[0][0] = 0;
    }
    if (!sym_cg || !it) return 0;
    JArr *batches[MAX_CAND / 10 + 4];
    int nb = 0;
    int cand_type = g_local_cand_type;
    int has_more = 0;
    int pool = 0;
    cand_filter_begin();
    if (first_page) {
        /* i0.g2：请求 T1(false) 批次；若过滤后为空且未到迭代尾，继续请求。 */
        int first_batch = daemon_batch_size(0);
        fprintf(stderr, "[daemon] first_page batch=%d kb=%d hw=%d large=%d alt=%d\n",
                first_batch, g_keyboard_type, g_host_hardware_kb,
                g_host_large_screen, g_host_alt_kb);
        while (nb < (int)(sizeof batches / sizeof batches[0]) &&
               pool < max_cand) {
            JArr *a = (JArr *)((void *(*)(void *, void *, long, int))sym_cg)(
                g_env, NULL, it, first_batch);
            if (!a) break;
            batches[nb++] = a;
            pool += a->len;
            int before = use_local ? g_local_cache.n : g_ct_n;
            if (use_local)
                cache_append_page(&g_local_cache, a, total_letters, max_cand, cand_type, 0);
            else
                daemon_copy_cand_page(a, total_letters, max_cand);
            int kept = (use_local ? g_local_cache.n : g_ct_n) - before;
            int end = a->len < first_batch;
            has_more = !end;
            if (kept > 0 || end || (use_local ? g_local_cache.n : g_ct_n) >= max_cand)
                break;
        }
    } else {
        /* 非逐键主路径保持全量拉取；每批仍按 g2 过滤。 */
        has_more = 0;
        for (int batch = 0; batch < (max_cand + 31) / 32; ++batch) {
            JArr *a = (JArr *)((void *(*)(void *, void *, long, int))sym_cg)(g_env, NULL, it, 32);
            if (!a) break;
            batches[nb++] = a;
            pool += a->len;
            if (use_local)
                cache_append_page(&g_local_cache, a, total_letters, max_cand, cand_type, 0);
            else
                daemon_copy_cand_page(a, total_letters, max_cand);
            int end = a->len < 32;
            if (end || (use_local ? g_local_cache.n : g_ct_n) >= max_cand) {
                has_more = !end;
                break;
            }
            has_more = 1;
        }
    }
    if (use_local) g_local_has_more = has_more;
    if (use_local) {
        if (g_local_cache.n > 0) {
            apply_pending_pinyin(g_local_cache.pinyin, g_local_cache.n,
                                 g_local_cache.txt[0]);
            display_set_from_cache(&g_local_cache);
        }
    } else if (g_ct_n > 0) {
        apply_pending_pinyin(g_cpinyin, g_ct_n, g_ct[0]);
    }
    daemon_release_cand_pages(batches, nb);
    if (g_cur_it && g_cur_it != it && sym_dci)
        ((void (*)(void *, void *, long))sym_dci)(g_env, NULL, g_cur_it);
    g_cur_it = it;
    return g_ct_n;
}

static int daemon_fetch_cands(void *sym_cg, void *sym_dci, long it,
                              size_t total_letters, int first_page) {
    return daemon_fetch_cands_ex(sym_cg, sym_dci, it, total_letters, first_page, 0);
}

static int daemon_fetch_cands_local(void *sym_cg, void *sym_dci, long it,
                                    size_t total_letters, int first_page) {
    return daemon_fetch_cands_ex(sym_cg, sym_dci, it, total_letters, first_page, 1);
}

/* 按微信式按需增量取候选：每次只向 iterator 要 want 个（默认由 MORE n 给）。
 * 本地缓存独立累加；若云端已合并，仅把新增本地候选追加到展示尾部，
 * 保持已有展示下标稳定，不丢云端合并前已经取到的本地前 10。 */
static int daemon_fetch_more(void *sym_cg, void *sym_dci, size_t total_letters, int want) {
    (void)sym_dci;
    if (!sym_cg || !g_cur_it || want <= 0) return 0;
    int max_cand = daemon_candidate_max();
    if (!g_local_active) {
        if (g_ct_n >= max_cand) return 0;
        if (want > max_cand - g_ct_n) want = max_cand - g_ct_n;
        int before = g_ct_n;
        JArr *a = (JArr *)((void *(*)(void *, void *, long, int))sym_cg)(
            g_env, NULL, g_cur_it, want);
        if (!a) return 0;
        daemon_copy_cand_page(a, total_letters, max_cand);
        daemon_release_cand_pages(&a, 1);
        return g_ct_n - before;
    }
    if (g_local_cache.n >= max_cand) return 0;
    if (want > max_cand - g_local_cache.n) want = max_cand - g_local_cache.n;
    int before_local = g_local_cache.n;
    JArr *batches[MAX_CAND / 10 + 4];
    int nb = 0, pool = 0;
    int cand_type = g_local_cand_type;
    cand_filter_begin();
    while (nb < (int)(sizeof batches / sizeof batches[0]) &&
           g_local_cache.n < max_cand && pool < max_cand) {
        JArr *a = (JArr *)((void *(*)(void *, void *, long, int))sym_cg)(
            g_env, NULL, g_cur_it, want);
        if (!a) break;
        batches[nb++] = a;
        pool += a->len;
        int before = g_local_cache.n;
        cache_append_page(&g_local_cache, a, total_letters, max_cand, cand_type, 0);
        int kept = g_local_cache.n - before;
        int end = a->len < want;
        g_local_has_more = !end;
        if (kept > 0 || end) break;
    }
    daemon_release_cand_pages(batches, nb);
    int added = g_local_cache.n - before_local;
    if (added <= 0) return 0;
    for (int i = before_local; i < g_local_cache.n; i++) {
        if (display_has_equal(&g_local_cache, i)) continue;
        display_append_from_cache(&g_local_cache, i);
    }
    if (g_local_cache.pinyin[0][0])
        snprintf(g_cpinyin[0], sizeof g_cpinyin[0], "%s", g_local_cache.pinyin[0]);
    return added;
}

static void daemon_free_it(void *sym_dci, long it) {
    if (it && it != g_cur_it && sym_dci) ((void (*)(void *, void *, long))sym_dci)(g_env, NULL, it);
}

/* 释放队列中尚未取走的候选事件（上一轮迟到的回调）。 */
static void daemon_drop_events(void *sym_dci) {
    CandEvent evs[CAND_QUEUE];
    pthread_mutex_lock(&g_cand_mu);
    int n = g_cand_qn;
    memcpy(evs, g_cand_q, sizeof evs[0] * n);
    g_cand_qn = 0;
    pthread_mutex_unlock(&g_cand_mu);
    for (int i = 0; i < n; i++) daemon_free_it(sym_dci, evs[i].it);
    if (n) fprintf(stderr, "[daemon] dropped %d late candidate events\n", n);
}

/* 释放尚未读取的云端结果 iterator（输入变化/会话重建/退出时调用）。 */
static void daemon_drop_cloud_events(void *sym_dci) {
    CloudEvent evs[CLOUD_QUEUE];
    pthread_mutex_lock(&g_cand_mu);
    int n = g_cloud_qn;
    memcpy(evs, g_cloud_q, sizeof evs[0] * n);
    g_cloud_qn = 0;
    pthread_mutex_unlock(&g_cand_mu);
    for (int i = 0; i < n; i++) daemon_free_it(sym_dci, evs[i].it);
    if (n) fprintf(stderr, "[daemon] dropped %d stale cloud events\n", n);
}

/* 取当前会话最新一条云端联想结果（MostLikely，type != 2），按
 * i0.OnCloudEngineResult + g2/p.g 语义重建联想候选缓存：云端候选先经
 * cache_append_page（字段提取 + g2 过滤），再按 d.equals（text + genType +
 * icon id）与本地联想去重，云端在前、本地独有追加。返回 1 表示有变化。 */
static int daemon_append_cloud_cands(void *sym_cg, void *sym_dci) {
    if (!sym_cg) return 0;
    CloudEvent evs[CLOUD_QUEUE];
    pthread_mutex_lock(&g_cand_mu);
    int n = g_cloud_qn;
    memcpy(evs, g_cloud_q, sizeof evs[0] * n);
    g_cloud_qn = 0;
    pthread_mutex_unlock(&g_cand_mu);
    long chosen = 0;
    int chosen_type = 0;
    for (int i = 0; i < n; i++) {
        if (evs[i].sid != g_active_sid || evs[i].type == 2) {
            daemon_free_it(sym_dci, evs[i].it);
            continue;
        }
        if (chosen) daemon_free_it(sym_dci, chosen);
        chosen = evs[i].it;
        chosen_type = evs[i].type;
        fprintf(stderr, "[daemon] cloud association event type=%d version=%d sid=%ld it=%#lx\n",
                evs[i].type, evs[i].version, evs[i].sid, (unsigned long)evs[i].it);
    }
    if (!chosen) return 0;
    int max_cand = MAX_CAND;
    const char *e = getenv("WETYPE_MAX_CAND");
    if (e) {
        long v = atol(e);
        if (v >= 10 && v < max_cand) max_cand = (int)v;
    }
    static CandCache cloudc;
    static CandCache localc;
    cache_clear(&cloudc);
    cache_clear(&localc);
    JArr *batches[MAX_CAND / 32 + 4];
    int nb = 0;
    int raw_total = 0, filtered_total = 0;
    cand_filter_begin();
    for (int batch = 0; batch < (max_cand + 31) / 32 &&
                        cloudc.n < max_cand; ++batch) {
        JArr *a = (JArr *)((void *(*)(void *, void *, long, int))sym_cg)(
            g_env, NULL, chosen, 32);
        if (!a) break;
        batches[nb++] = a;
        raw_total += a->len;
        cache_append_page(&cloudc, a, 0, max_cand, chosen_type, 1);
        filtered_total += g_last_page_filtered;
        if (a->len < 32) break;
    }
    daemon_release_cand_pages(batches, nb);
    daemon_free_it(sym_dci, chosen);
    fprintf(stderr, "[daemon] cloud association pull type=%d raw=%d kept=%d filtered_g2=%d\n",
            chosen_type, raw_total, cloudc.n, filtered_total);
    for (int i = 0; i < cloudc.n && i < 4; i++) {
        fprintf(stderr,
                "[daemon] cloud assoc candidate[%d] text=\"%s\" kind=%d flag=%#llx "
                "mlt=%d origin=%d source=%d icon=%d/%d cloud=%d\n",
                i, cloudc.txt[i], cloudc.kind[i], cloudc.flag[i],
                cloudc.most_likely_type[i], cloudc.origin_kind[i],
                cloudc.source[i], (int)cloudc.has_icon[i], cloudc.icon_id[i],
                cand_is_cloud(&cloudc, i));
    }
    if (cloudc.n == 0) return 0;

    cache_from_display(&localc);
    int old_n = localc.n;
    int changed = 1;
    cid_copies_clear();
    g_ct_n = 0;
    g_cpinyin[0][0] = 0;
    int cloud_kept = 0, local_kept = 0;
    for (int i = 0; i < cloudc.n; i++) {
        display_append_from_cache(&cloudc, i);
        cloud_kept++;
    }
    for (int i = 0; i < localc.n && g_ct_n < max_cand; i++) {
        if (display_has_equal(&localc, i)) continue;
        display_append_from_cache(&localc, i);
        local_kept++;
    }
    changed = (g_ct_n != old_n);
    if (!changed) {
        for (int i = 0; i < g_ct_n; i++) {
            if (strcmp(g_ct[i], localc.txt[i])) { changed = 1; break; }
        }
    }
    if (localc.pinyin[0][0])
        snprintf(g_cpinyin[0], sizeof g_cpinyin[0], "%s", localc.pinyin[0]);
    fprintf(stderr,
            "[daemon] cloud association merge type=%d local=%d cloud=%d out=%d "
            "kept_cloud=%d kept_local=%d filtered_g2=%d branch=most_likely\n",
            chosen_type, old_n, cloudc.n, g_ct_n, cloud_kept, local_kept,
            filtered_total);
    return changed ? 1 : 0;
}

/* 取与当前输入匹配的云端 ProcessInput（type=2/3）结果，按微信客户端
 * C0996a.f 的 cloud input/correction 分支用云端候选替换当前候选缓存
 * （不再追加本地候选）。type!=2/3 的结果留在队列里供 A/CA 联想使用。
 * 返回 1 表示候选顺序/内容发生变化。 */
static int daemon_append_cloud_input(void *sym_cg, void *sym_dci,
                                     const char *want_input) {
    if (!sym_cg || !want_input || !*want_input) return 0;
    size_t total_letters = 0;
    for (const char *p = want_input; *p; p++) {
        if ((*p >= 'a' && *p <= 'z') || (*p >= 'A' && *p <= 'Z') ||
            (*p >= '0' && *p <= '9'))
            total_letters++;
    }
    if (total_letters == 0) total_letters = strlen(want_input);

    CloudEvent chosen;
    memset(&chosen, 0, sizeof chosen);
    CloudEvent stale[CLOUD_QUEUE];
    int stale_n = 0;
    CloudEvent keep[CLOUD_QUEUE];
    int keep_n = 0;
    pthread_mutex_lock(&g_cand_mu);
    for (int i = 0; i < g_cloud_qn; i++) {
        CloudEvent *ev = &g_cloud_q[i];
        if (ev->sid != g_active_sid) {
            stale[stale_n++] = *ev;
        } else if (ev->type == 2 || ev->type == 3) {
            if (strcmp(ev->input, want_input) != 0) {
                stale[stale_n++] = *ev;
            } else {
                if (chosen.it) stale[stale_n++] = chosen;
                chosen = *ev;
            }
        } else {
            keep[keep_n++] = *ev;
        }
    }
    g_cloud_qn = keep_n;
    for (int i = 0; i < keep_n; i++) g_cloud_q[i] = keep[i];
    pthread_mutex_unlock(&g_cand_mu);
    for (int i = 0; i < stale_n; i++) daemon_free_it(sym_dci, stale[i].it);
    if (!chosen.it) return 0;
    fprintf(stderr, "[daemon] cloud input event type=%d version=%d input=\"%s\" it=%#lx\n",
            chosen.type, chosen.version, chosen.input, (unsigned long)chosen.it);

    int max_cand = MAX_CAND;
    const char *e = getenv("WETYPE_MAX_CAND");
    if (e) {
        long v = atol(e);
        if (v >= 10 && v < max_cand) max_cand = (int)v;
    }
    cache_clear(&g_cloud_cache);
    JArr *batches[MAX_CAND / 32 + 4];
    int nb = 0;
    int raw_total = 0, filtered_total = 0;
    cand_filter_begin();
    for (int batch = 0; batch < (max_cand + 31) / 32 &&
                        g_cloud_cache.n < max_cand; ++batch) {
        JArr *a = (JArr *)((void *(*)(void *, void *, long, int))sym_cg)(
            g_env, NULL, chosen.it, 32);
        if (!a) break;
        batches[nb++] = a;
        raw_total += a->len;
        cache_append_page(&g_cloud_cache, a, total_letters, max_cand,
                          chosen.type, 1);
        filtered_total += g_last_page_filtered;
        if (a->len < 32) break;
    }
    daemon_release_cand_pages(batches, nb);
    daemon_free_it(sym_dci, chosen.it);
    fprintf(stderr, "[daemon] cloud pull type=%d raw=%d kept=%d filtered_g2=%d\n",
            chosen.type, raw_total, g_cloud_cache.n, filtered_total);
    for (int i = 0; i < g_cloud_cache.n && i < 4; i++) {
        fprintf(stderr,
                "[daemon] cloud candidate[%d] text=\"%s\" cover=%d kind=%d "
                "flag=%#llx mlt=%d origin=%d source=%d icon=%d/%d cloud=%d id_len=%ld\n",
                i, g_cloud_cache.txt[i], g_cloud_cache.cover[i],
                g_cloud_cache.kind[i], g_cloud_cache.flag[i],
                g_cloud_cache.most_likely_type[i], g_cloud_cache.origin_kind[i],
                g_cloud_cache.source[i], (int)g_cloud_cache.has_icon[i],
                g_cloud_cache.icon_id[i], cand_is_cloud(&g_cloud_cache, i),
                g_cloud_cache.id[i] ? g_cloud_cache.id[i]->len : 0);
    }
    if (g_cloud_cache.n == 0) return 0;
    if (!g_local_active) {
        cache_from_display(&g_local_cache);
        g_local_active = 1;
    }
    g_cloud_active = 1;
    /* CloudEngineResult.type：2 -> c0.b(ProcessInput=1)，3 -> c0.c(MostLikely=2)。 */
    int content_type = chosen.type == 2 ? 1 : 2;
    daemon_merge_cloud_input(content_type, g_local_has_more, 0, 0);
    return 1;
}

static long mono_ms(void) {
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000L + ts.tv_nsec / 1000000L;
}

/* 等与 expected（C 以来发送的全部字母）一致的候选并返回其 iterator。
 * 候选事件自带 PendingInputV2 的完整可见文本（PendingSelectedText /
 * PendingExactlyMatch / PendingReplacement.from ...），其字母序列就是引擎
 * 当前持有的输入串；与 expected 相等（T9 按按键组匹配）即为精确命中，旧输入
 * 的迟到事件释放并继续等，不靠静默窗猜测纠错是否改写输入。
 * expected 必须非空；联想/选词后等无输入串场景用 daemon_wait_first，
 * 调用前已 drop 旧事件，事件按 sid 归属当前会话。 */
static long daemon_wait_cand(const char *expected, int timeout_ms,
                             void *sym_dci, int *exact) {
    const long t0 = mono_ms();
    long best = 0;
    int skipped = 0;
    *exact = 0;
    if (!expected || !*expected) return 0;
    pthread_mutex_lock(&g_cand_mu);
    for (;;) {
        if (g_cand_qn) {
            CandEvent evs[CAND_QUEUE];
            int n = g_cand_qn;
            memcpy(evs, g_cand_q, sizeof evs[0] * n);
            g_cand_qn = 0;
            pthread_mutex_unlock(&g_cand_mu);
            for (int i = 0; i < n; i++) {
                if(evs[i].sid!=g_active_sid){daemon_free_it(sym_dci,evs[i].it);continue;}
                g_native_version=evs[i].version;
                if (best) { daemon_free_it(sym_dci, best); skipped++; }
                best = evs[i].it;
                g_local_cand_type = evs[i].type;
                memcpy(g_fetch_internal, evs[i].internal, sizeof g_fetch_internal);
                set_last_input(evs[i].known ? evs[i].input : "");
                *exact = evs[i].known &&
                         ((!strcmp(evs[i].input, expected)) ||
                          t9_input_matches(evs[i].input));
                if (!*exact)
                    fprintf(stderr, "[daemon] candidate event input=\"%s\" known=%d sent=\"%s\" (not current)\n",
                            evs[i].known ? evs[i].input : "?", evs[i].known, expected);
            }
            if (*exact) break;
            pthread_mutex_lock(&g_cand_mu);
            continue;
        }
        const long now = mono_ms();
        long until = t0 + timeout_ms;
        if (now >= until) { pthread_mutex_unlock(&g_cand_mu); break; }
        struct timespec ts;
        clock_gettime(CLOCK_REALTIME, &ts);
        ts.tv_sec += (until - now) / 1000;
        ts.tv_nsec += ((until - now) % 1000) * 1000000L;
        if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }
        pthread_cond_timedwait(&g_cand_cv, &g_cand_mu, &ts);
    }
    fprintf(stderr, "[daemon] wait_cand took %ld ms exact=%d skipped=%d found=%d\n",
            mono_ms() - t0, *exact, skipped, best != 0);
    return best;
}

/* 取当前会话的第一个候选事件（不要求 PendingInputV2 已知）。
 * 选词（带 suffix）后引擎回调不保证先推 PendingInputV2；首个新事件即剩余
 * 输入的候选列表，与官方客户端 onCandidateListUpdate 的语义一致。 */
static long daemon_wait_first(int timeout_ms, void *sym_dci, int *found) {
    const long t0 = mono_ms();
    *found = 0;
    pthread_mutex_lock(&g_cand_mu);
    for (;;) {
        if (g_cand_qn) {
            CandEvent evs[CAND_QUEUE];
            int n = g_cand_qn;
            memcpy(evs, g_cand_q, sizeof evs[0] * n);
            g_cand_qn = 0;
            pthread_mutex_unlock(&g_cand_mu);
            long chosen = 0;
            for (int i = 0; i < n; i++) {
                if (evs[i].sid != g_active_sid) { daemon_free_it(sym_dci, evs[i].it); continue; }
                if (chosen) daemon_free_it(sym_dci, chosen);
                chosen = evs[i].it;
                g_local_cand_type = evs[i].type;
                g_native_version = evs[i].version;
                memcpy(g_fetch_internal, evs[i].internal, sizeof g_fetch_internal);
                set_last_input(evs[i].known ? evs[i].input : "");
            }
            if (chosen) { *found = 1; return chosen; }
            pthread_mutex_lock(&g_cand_mu);
            continue;
        }
        long now = mono_ms();
        if (now >= t0 + timeout_ms) { pthread_mutex_unlock(&g_cand_mu); return 0; }
        struct timespec ts;
        clock_gettime(CLOCK_REALTIME, &ts);
        long wait = t0 + timeout_ms - now;
        ts.tv_sec += wait / 1000;
        ts.tv_nsec += (wait % 1000) * 1000000L;
        if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }
        pthread_cond_timedwait(&g_cand_cv, &g_cand_mu, &ts);
    }
}

/* 从候选事件带回的 PendingInput 可见字母串重同步已送按键：
 * 26 键直接用字母串；T9 把字母反查为按键组数字串，保持 sent 与当前键盘
 * 模式同形，供后续 B/T/S/DL 的匹配与 cover 换算使用。 */
static void resync_sent(char *sent, size_t *sent_n, int *sent_known,
                        const char *input, int t9_mode) {
    if (!input || !*input) return;
    size_t n = 0;
    if (!t9_mode) {
        n = strlen(input);
        if (n >= 256) n = 255;
        memcpy(sent, input, n);
    } else {
        for (const char *q = input; *q && n + 1 < 256; q++) {
            char d = t9_digit_for(*q);
            if (d) sent[n++] = d;
        }
    }
    sent[n] = 0;
    *sent_n = n;
    *sent_known = 1;
}

/* 取队列中与 want 匹配的最新候选事件（不等待）。
 * mode 0 = 输入串精确匹配；1 = T9 按键组匹配；2 = 任取当前会话最新事件。 */
static long daemon_take_queued(const char *want, int mode, void *sym_dci) {
    CandEvent evs[CAND_QUEUE];
    pthread_mutex_lock(&g_cand_mu);
    int n = g_cand_qn;
    memcpy(evs, g_cand_q, sizeof evs[0] * n);
    g_cand_qn = 0;
    pthread_mutex_unlock(&g_cand_mu);
    long chosen = 0;
    for (int i = 0; i < n; i++) {
        if (evs[i].sid != g_active_sid) { daemon_free_it(sym_dci, evs[i].it); continue; }
        int match;
        if (mode == 2) match = 1;
        else if (mode == 1)
            match = evs[i].known &&
                    ((want[0] && !strcmp(evs[i].input, want)) ||
                     t9_pattern_matches(want, evs[i].input));
        else
            match = evs[i].known && want[0] && !strcmp(evs[i].input, want);
        if (!match) { daemon_free_it(sym_dci, evs[i].it); continue; }
        if (chosen) daemon_free_it(sym_dci, chosen);
        chosen = evs[i].it;
        g_local_cand_type = evs[i].type;
        g_native_version = evs[i].version;
        memcpy(g_fetch_internal, evs[i].internal, sizeof g_fetch_internal);
        set_last_input(evs[i].known ? evs[i].input : "");
    }
    return chosen;
}

/* 输入一个键：op='d'/'u' */
static void daemon_key(void *sym_pi, long sid, char op, const char *payload) {
    static char buf[64];
    snprintf(buf, sizeof buf, "%c %s", op, payload);
    JObj in; memset(&in, 0, sizeof in); in.cls = "java/lang/String";
    obj_set(&in, ".str", 's', buf);
    ((int (*)(void *, void *, long, void *, void *))sym_pi)(g_env, NULL, sid, &in, NULL);
}

/* create_session 已注册 JNI listener，daemon 不需要额外的 native 探针。 */
static long daemon_new_session(void *sym_cs) {
    g_local_cand_type = 0;
    blacklist_clear();
    apply_plus_config();
    apply_aux_config();
    return ((long (*)(void *, void *, void *))sym_cs)(g_env, NULL, &g_sesscfg);
}

/* 回复候选行。spans 模式下每项为 "@C<覆盖字母数>:<文本>"，供前端部分选词。 */
static void proto_buf_append(char **buf, size_t *len, size_t *cap, const char *s, size_t n) {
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

static void daemon_reply_cands(int got, int spans) {
    if (got > 0) {
        fprintf(stderr, "[daemon] response=CAND count=%d iterator=%#lx\n", g_ct_n, g_cur_it);
        char *buf = NULL;
        size_t len = 0, cap = 0;
        proto_buf_append(&buf, &len, &cap, "CAND", 4);
        for (int i = 0; i < g_ct_n; i++) {
            char tmp[320];
            int n;
            if (spans)
                n = snprintf(tmp, sizeof tmp, "\t@C%d:%s", g_ccover[i] > 0 ? g_ccover[i] : 0, g_ct[i]);
            else
                n = snprintf(tmp, sizeof tmp, "\t%s", g_ct[i]);
            if (n > 0) {
                if ((size_t)n >= sizeof tmp) n = (int)sizeof tmp - 1;
                proto_buf_append(&buf, &len, &cap, tmp, (size_t)n);
            }
        }
        if (g_cpinyin[0][0]) {
            proto_buf_append(&buf, &len, &cap, "\t@P:", 4);
            proto_buf_append(&buf, &len, &cap, g_cpinyin[0], strlen(g_cpinyin[0]));
        }
        if (g_last_input[0]) {
            proto_buf_append(&buf, &len, &cap, "\t@N:", 4);
            proto_buf_append(&buf, &len, &cap, g_last_input, strlen(g_last_input));
        }
        pthread_mutex_lock(&g_syll_mu);
        if (g_syll_n > 0) {
            proto_buf_append(&buf, &len, &cap, "\t@S:", 4);
            for (int i = 0; i < g_syll_n; i++) {
                if (i) proto_buf_append(&buf, &len, &cap, ",", 1);
                proto_buf_append(&buf, &len, &cap, g_syll_opts[i], strlen(g_syll_opts[i]));
            }
        }
        pthread_mutex_unlock(&g_syll_mu);
        proto_buf_append(&buf, &len, &cap, "\n", 1);
        if (buf) {
            size_t off = 0;
            while (off < len) {
                ssize_t w = write(g_proto_fd, buf + off, len - off);
                if (w < 0) {
                    if (errno == EINTR) continue;
                    fprintf(stderr, "[proto] write FAIL fd=%d errno=%d\n", g_proto_fd, errno);
                    break;
                }
                off += (size_t)w;
            }
            free(buf);
        }
    } else {
        proto_printf("EMPTY\n");
    }
    fflush(NULL);
}

/* 调用官方 select_candidate：当前候选缓存 g_ct/g_cid 中第 idx 项。 */
static void daemon_call_select(void *sym_sc, long sid, int idx) {
    if (!sym_sc || idx < 0 || idx >= g_ct_n) return;
    static JObj sel;
    memset(&sel, 0, sizeof sel);
    sel.cls = "java/lang/String";
    obj_set(&sel, ".str", 's', g_ct[idx]);
    static unsigned char auxbuf[16];
    static JBytes aux;
    int32_t ax = idx, ay = 0;
    struct timespec rts;
    clock_gettime(CLOCK_REALTIME, &rts);
    int64_t at = (int64_t)rts.tv_sec * 1000 + rts.tv_nsec / 1000000;
    memcpy(auxbuf, &ax, 4);
    memcpy(auxbuf + 4, &ay, 4);
    memcpy(auxbuf + 8, &at, 8);
    memset(&aux, 0, sizeof aux);
    aux.magic = JB_MAGIC;
    aux.data = auxbuf;
    aux.len = 16;
    static JObj disp[10];
    static void *disp_elem[10];
    int dn = 0;
    for (int di = 0; di < g_ct_n && dn < 10; di++) {
        const char *dt = g_ct[di];
        JBytes *did = g_cid[di];
        if (!dt || !did || !did->data) continue;
        JObj *d = &disp[dn];
        memset(d, 0, sizeof *d);
        d->cls = "com/tencent/wxhld/info/DisplayCandidates";
        obj_set(d, "text", 'o', str_obj(dt));
        obj_set(d, "dict_kind", 'i', (void *)(long)g_ckind[di]);
        obj_set(d, "id", 'o', did);
        disp_elem[dn] = d;
        dn++;
    }
    JArr disp_arr;
    disp_arr.elem = disp_elem;
    disp_arr.len = dn;
    ((void (*)(void *, void *, long, void *, void *, void *, void *, void *, void *, void *))sym_sc)
        (g_env, NULL, sid, &sel, g_cid[idx], NULL, &aux, &disp_arr, NULL, NULL);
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
static int cmd_read(char *line, size_t cap, int block) {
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
static int cmd_next_is_batch(void) {
    while (!memchr(g_in, '\n', g_in_len))
        if (!cmd_fill(0)) return 0;
    return g_in_len > 2 && g_in[0] == 'B' && g_in[1] == ' ';
}

/* 十六进制字符 → 0..15，非法返回 -1。 */
static int hexv(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

/* T9 按键组：唯一字母表，按数字键 '2'..'9' 索引。 */
static const char *t9_group(int digit) {
    static const char *g[8] = {
        "abc","def","ghi","jkl","mno","pqrs","tuv","wxyz"
    };
    return (digit >= '2' && digit <= '9') ? g[digit - '2'] : NULL;
}

static char *hex_to_alloc(const char *tok) {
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
static void daemon_apply_context(void *h, long sid) {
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
static void run_daemon(void *h, long sid) {
    {   /* 回收配置：宽限期、开关、诊断；daemon 启动前的登记项永不回收 */
        const char *e;
        if ((e = getenv("WETYPE_GC_MS")) && *e) g_gc_grace_ms = atol(e);
        if ((e = getenv("WETYPE_GC_OFF")) && *e && strcmp(e, "0")) g_gc_off = 1;
        if ((e = getenv("WETYPE_GC_DEBUG")) && *e && strcmp(e, "0")) g_gc_debug = 1;
        pthread_mutex_lock(&g_reg_mu);
        g_reg_keep_from = g_regn;
        pthread_mutex_unlock(&g_reg_mu);
    }
    void *sym_pi  = dlsym(h, "_Z13process_inputP7_JNIEnvP8_jobjectlP8_jstringP11_jbyteArray");
    void *sym_cg  = dlsym(h, "_Z15candidate_get_nP7_JNIEnvP8_jobjectli");
    g_sym_syl = dlsym(h, "_Z24look_up_syllable_by_wordP7_JNIEnvP8_jobjectP8_jstring");
    if (!g_sym_syl) g_sym_syl = dlsym(h, "look_up_syllable_by_word");
    void *sym_sc  = dlsym(h, "_Z16select_candidateP7_JNIEnvP8_jobjectlP8_jstringP11_jbyteArrayS4_S6_P13_jobjectArrayS2_");
    void *sym_cs  = dlsym(h, "_Z14create_sessionP7_JNIEnvP8_jobjectS2_");
    void *sym_ds  = dlsym(h, "_Z15destroy_sessionP7_JNIEnvP8_jobjectl");
    /* Itanium ABI 的长度是 25，不是 17；空 deleter 会使整个惰性搜索图滞留。 */
    void *sym_dci = dlsym(h, "_Z25delete_candidate_iteratorP7_JNIEnvP8_jobjectl");
    if (!sym_dci) sym_dci = dlsym(h, "delete_candidate_iterator");
    /* 官方退格：WxhldApi.drop_last(JNIEnv*, jobject, long session, int n, byte[] aux)
     * 微信输入法的删除键走 i0.H1(len) -> dropLastCharImpl -> EngineCallImpl.dropLast
     * (com/tencent/wetype/plugin/hld/engine/b.java:907) -> WxhldApi.drop_last
     * (com/tencent/wxhld/WxhldApi.java:296)。aux 传 null 与客户端一致
     * (aVar.t(session, len, null, this))。 */
    void *sym_dl = dlsym(h, "_Z9drop_lastP7_JNIEnvP8_jobjectliP11_jbyteArray");
    if (!sym_dl) sym_dl = dlsym(h, "drop_last");
    if (!sym_dci) {
        fprintf(stderr, "[daemon] required delete_candidate_iterator NOT FOUND; refusing to leak native iterators\n");
        return;
    }
    /* 会话 TTL 管理不是 iterator 析构；iterator 必须单独归还引擎。 */
    void *(*sym_gc)(void *, void *) = (void *(*)(void *, void *))dlsym(h, "_Z11gc_sessionsP7_JNIEnvP8_jobject");
    if (!sym_gc) sym_gc = (void *(*)(void *, void *))dlsym(h, "gc_sessions");
    static int gc_every = -1;   /* 每 N 次请求调一次 gc_sessions，0=每次，-1 默认 1 */
    if (gc_every < 0) {
        const char *e = getenv("WETYPE_GC_SESSIONS_EVERY");
        gc_every = e ? atoi(e) : 1;
    }
    long since_gc = 0;
    g_native_dci=sym_dci;g_active_sid=sid;

    static char line[131080]; /* 常用语只读推荐码查询允许多行文本的十六进制传输。 */
    char sent[256] = "";    /* C 以来发送的字母，用于识别当前输入的候选 */
    size_t sent_n = 0;
    int sent_known = 1;     /* 0: 部分选词或超长后无法与 PendingInput 对齐 */
    int spans = 0;          /* OPT spans: 候选带覆盖长度，S 部分选词回复剩余候选 */
    int t9_mode = 0;        /* 当前输入模式：T 命令为 1，B/L 为 0 */
    /* 官方 warmUpEngine 节流：客户端在会话创建成功后对中文 9/26 键调用
     * warm_up_session，间隔 engine_warm_up_interval=30s（key/d.java:1425）。 */
    long last_warm_ms = 0;
    if (!g_tac_valid) {
        memset(&g_tac, 0, sizeof g_tac);
        g_tac.magic = JO_MAGIC;
        g_tac.cls = "com/tencent/wxhld/info/TextAroundCursor";
    }
    proto_printf("READY\n");
    while (cmd_read(line, sizeof line, 1)) {
        size_t L = strlen(line);
        while (L && (line[L-1] == '\n' || line[L-1] == '\r')) line[--L] = 0;
        if (L == 0) continue;
        fprintf(stderr, "[daemon] command=%c bytes=%zu session=%ld\n",
                line[0], L, sid);
        if (!strcmp(line, "Q")) break;
        if (!strcmp(line, "PING")) { proto_printf("PONG\n"); fflush(NULL); fprintf(stderr, "[daemon] -> PONG\n"); continue; }
        if (!strncmp(line, "COSDONE ", 8)) {   /* 宿主完成 COS 传输（静默，无应答） */
            int job = 0, code = 0;
            if (sscanf(line + 8, "%d %d", &job, &code) == 2) {
                fprintf(stderr, "[cos] complete job=%d code=%d\n", job, code);
                cos_job_complete(job, code);
            }
            continue;
        }
        if (!strncmp(line, "HOTW ", 5)) {   /* 枚举引擎常用语：HOTW offset,limit */
            int off = 0, lim = 50;
            if (sscanf(line + 5, "%d,%d", &off, &lim) != 2 || lim <= 0) {
                proto_printf("ERR\n"); fflush(NULL); continue;
            }
            if (lim > 500) lim = 500;
            typedef void *(*hotw_fn)(void *, void *, int, int);
            hotw_fn fn = (hotw_fn)dlsym(h, "_Z25get_user_hot_word_by_rankP7_JNIEnvP8_jobjectii");
            if (!fn) { proto_printf("ERR\n"); fflush(NULL); continue; }
            void *arr = fn(g_env, NULL, off, lim);
            long n = arr ? F_GetArrayLength(g_env, arr) : 0;
            proto_printf("HW %ld", n);
            for (long i = 0; i < n; i++) {
                JObj *o = F_GetObjectArrayElement(g_env, arr, i);
                JField *fw = o ? obj_get(o, "words") : NULL;
                JField *fk = o ? obj_get(o, "kind") : NULL;
                JField *ff = o ? obj_get(o, "flag") : NULL;
                JField *fi = o ? obj_get(o, "id") : NULL;
                JField *fy = o ? obj_get(o, "key") : NULL;
                JField *fp = o ? obj_get(o, "file_path") : NULL;
                JField *ft = o ? obj_get(o, "thumb") : NULL;
                const char *word = (fw && fw->type == 's' && fw->val) ? (const char *)fw->val : "";
                const char *id = (fi && fi->type == 's' && fi->val) ? (const char *)fi->val : "";
                const char *key = (fy && fy->type == 's' && fy->val) ? (const char *)fy->val : "";
                const char *file_path = (fp && fp->type == 's' && fp->val) ? (const char *)fp->val : "";
                const char *thumb = (ft && ft->type == 's' && ft->val) ? (const char *)ft->val : "";
                char *hi = hex_dup(id), *hk = hex_dup(key), *hw = hex_dup(word);
                char *hf = hex_dup(file_path), *ht = hex_dup(thumb);
                proto_printf("\t%d,%d,%s,%s,%s,%s,%s",
                             fk ? (int)(long)fk->val : 0,
                             ff ? (int)(long)ff->val : 0,
                             hi ? hi : "", hk ? hk : "", hw ? hw : "",
                             hf ? hf : "", ht ? ht : "");
                free(hi); free(hk); free(hw); free(hf); free(ht);
            }
            proto_printf("\n"); fflush(NULL);
            continue;
        }
        if (!strncmp(line, "HOTWSET ", 8)) {   /* 新增/修改/置顶/删除常用语 */
            char *save = NULL;
            char *tkind = strtok_r(line + 8, " ", &save);
            char *tflag = strtok_r(NULL, " ", &save);
            char *tid = strtok_r(NULL, " ", &save);
            char *tkey = strtok_r(NULL, " ", &save);
            char *twords = strtok_r(NULL, " ", &save);
            if (!tkind || !tflag || !tid || !tkey || !twords) {
                proto_printf("ERR\n"); fflush(NULL); continue;
            }
            int kind = atoi(tkind), flag = atoi(tflag);
            char *id = strcmp(tid, "-") == 0 ? strdup("") : hex_to_alloc(tid);
            char *key = strcmp(tkey, "-") == 0 ? strdup("") : hex_to_alloc(tkey);
            char *words = NULL;
            if (strcmp(twords, "NULL") != 0) {
                words = strcmp(twords, "-") == 0 ? strdup("") : hex_to_alloc(twords);
                if (!words) { free(id); free(key); proto_printf("ERR\n"); fflush(NULL); continue; }
            }
            if (!id || !key) { free(id); free(key); free(words); proto_printf("ERR\n"); fflush(NULL); continue; }
            typedef long (*hotwset_fn)(void *, void *, void *);
            hotwset_fn fn = (hotwset_fn)dlsym(h, "_Z17set_user_hot_wordP7_JNIEnvP8_jobjectS2_");
            if (!fn) {
                free(id); free(key); free(words);
                proto_printf("ERR\n"); fflush(NULL); continue;
            }
            JObj hw;
            memset(&hw, 0, sizeof hw);
            hw.magic = JO_MAGIC;
            hw.cls = "com/tencent/wxhld/info/UserHotWordInfo";
            obj_set(&hw, "id", 's', id);
            obj_set(&hw, "key", 's', key);
            if (words) obj_set(&hw, "words", 's', words);
            else obj_set(&hw, "words", 'o', NULL);
            obj_set(&hw, "kind", 'i', (void *)(long)kind);
            obj_set(&hw, "flag", 'i', (void *)(long)flag);
            long ok = fn(g_env, NULL, &hw);
            fprintf(stderr, "[daemon] set_user_hot_word kind=%d flag=%d id_len=%zu key_len=%zu words=%s ok=%ld\n",
                    kind, flag, strlen(id), strlen(key), words ? "str" : "null", ok);
            free(id); free(key); free(words);
            proto_printf(ok ? "OK\n" : "NO\n");
            fflush(NULL);
            continue;
        }
        if (!strncmp(line, "GROUP ", 6)) {   /* 设备组信息：gid,func_switch,hot_word_ver */
            long gid = 0, fs = 0, hv = 0;
            if (sscanf(line + 6, "%ld,%ld,%ld", &gid, &fs, &hv) == 3) {
                int changed = !g_group_seen || g_group_id != gid ||
                    g_group_fs != fs || g_group_hv != hv;
                g_group_id = gid;
                g_group_fs = fs;
                g_group_hv = hv;
                g_group_seen = 1;
                apply_group_sync_config();
                fprintf(stderr, "[daemon] group_sync gid=%ld fs=%ld hv=%ld changed=%d\n",
                        gid, fs, hv, changed);
                if (changed) {
                    void *gic = dlsym(h, "_Z18group_info_changedP7_JNIEnvP7_jclassP8_jobject");
                    if (gic) {
                        memset(&g_group_info, 0, sizeof g_group_info);
                        g_group_info.magic = JO_MAGIC;
                        g_group_info.cls = "com/tencent/wxhld/info/GroupSyncInfo";
                        obj_set(&g_group_info, "info_unknown", 'z',
                                (void *)(long)(gid <= 0));
                        obj_set(&g_group_info, "fast_sync_for_debug", 'z', (void *)0);
                        obj_set(&g_group_info, "group_id", 'l', (void *)(long)gid);
                        obj_set(&g_group_info, "func_switch", 'l',
                                (void *)(long)((gid > 0 && g_plus_mode) ? fs : 0));
                        obj_set(&g_group_info, "hot_word_current_ver", 'l', (void *)(long)hv);
                        ((void (*)(void *, void *, void *))gic)(g_env, NULL, &g_group_info);
                        fprintf(stderr, "[daemon] group_info_changed delivered gid=%ld fs=%ld hv=%ld\n",
                                gid, fs, hv);
                    } else {
                        fprintf(stderr, "[daemon] group_info_changed symbol missing\n");
                    }
                }
                proto_printf("OK\n");
            } else {
                proto_printf("ERR\n");
            }
            fflush(NULL);
            continue;
        }
        if (!strncmp(line, "CLOUD ", 6)) {   /* 拼写 Plus 总开关：重建会话前设置 */
            g_plus_mode = atoi(line + 6) != 0;
            apply_plus_config();
            int special = is_special_keyboard_input();
            fprintf(stderr,
                    "[daemon] plus=%d smart=%d correct=%d emoji=%d kaomoji=%d special=%d "
                    "cloud_search=%d cloud_ml=%d cloud_correct=%d text_rec=%d local_correct=%d\n",
                    g_plus_mode, g_smart_spelling, g_spelling_correct, g_emoji, g_kaomoji,
                    special,
                    g_plus_mode && g_smart_spelling && !special,
                    g_plus_mode && (g_smart_spelling || g_emoji || g_kaomoji) && !special,
                    g_plus_mode && g_spelling_correct && !special,
                    g_plus_mode && g_association && !special,
                    !g_plus_mode && g_spelling_correct);
            proto_printf("OK\n"); fflush(NULL);
            continue;
        }
        if (!strncmp(line, "PLUS ", 5)) {   /* 拼音 Plus 子开关：smart correct emoji kaomoji */
            int smart = 0, correct = 0, emoji = 0, kaomoji = 0;
            if (sscanf(line + 5, "%d %d %d %d", &smart, &correct, &emoji, &kaomoji) == 4) {
                g_smart_spelling = smart != 0;
                g_spelling_correct = correct != 0;
                g_emoji = emoji != 0;
                g_kaomoji = kaomoji != 0;
                apply_plus_config();
                fprintf(stderr, "[daemon] plus sub smart=%d correct=%d emoji=%d kaomoji=%d\n",
                        g_smart_spelling, g_spelling_correct, g_emoji, g_kaomoji);
                proto_printf("OK\n");
            } else {
                proto_printf("ERR\n");
            }
            fflush(NULL);
            continue;
        }
        if (!strncmp(line, "AUX ", 4)) {   /* 辅助输入：fuzzy mask(hex) english association */
            unsigned int mask = 0;
            int english = 0, association = 0;
            if (sscanf(line + 4, "%x %d %d", &mask, &english, &association) == 3) {
                g_fuzzy_flags = (uint32_t)mask;
                g_english_autocorrect = english != 0;
                g_association = association != 0;
                apply_aux_config();
                fprintf(stderr, "[daemon] aux fuzzy=%x english=%d association=%d\n",
                        g_fuzzy_flags, g_english_autocorrect, g_association);
                proto_printf("OK\n");
            } else {
                proto_printf("ERR\n");
            }
            fflush(NULL);
            continue;
        }
        if (!strcmp(line, "OPT spans")) { spans = 1; proto_printf("OK\n"); fflush(NULL); continue; }
        if (!strcmp(line, "MORE") || !strncmp(line, "MORE ", 5)) {   /* 按需续取 n 个候选；MORE n preFetch */
            if (!g_cur_it) { proto_printf("ERR\n"); fflush(NULL); continue; }
            int want = 0, pre_fetch = 0;
            if (line[4] == ' ') {
                if (sscanf(line + 5, "%d %d", &want, &pre_fetch) < 1) want = 0;
            }
            if (want <= 0) want = daemon_batch_size(pre_fetch);
            size_t total = sent_known ? sent_n : strlen(g_last_input);
            int added = daemon_fetch_more(sym_cg, sym_dci, total, want);
            fprintf(stderr, "[daemon] more added=%d want=%d prefetch=%d total=%d input=\"%s\"\n",
                    added, want, pre_fetch, g_ct_n, g_last_input);
            if (added > 0) daemon_reply_cands(g_ct_n, spans);
            else proto_printf("ERR\n");
            fflush(NULL);
            continue;
        }
        /* BLK <index> <wordhex>：微信官方 add_word_to_user_block_list(session, word, id, false)。
         * 候选 id 复用 g_cid 中本轮 candidate_get_n 返回的副本。 */
        if (!strncmp(line, "BLK ", 4)) {
            char *endp = NULL;
            long idx = strtol(line + 4, &endp, 10);
            char *word = (endp && *endp == ' ') ? hex_to_alloc(endp + 1) : NULL;
            void *fn = dlsym(h, "_Z27add_word_to_user_block_listP7_JNIEnvP7_jclasslP8_jstringP11_jbyteArrayh");
            if (!fn) fn = dlsym(h, "add_word_to_user_block_list");
            if (!word || !fn || !sid || idx < 0 || idx >= g_ct_n ||
                !g_cid[idx] || !g_cid[idx]->data || strcmp(g_ct[idx], word) != 0) {
                if (word) {
                    long found = -1;
                    for (int i = 0; i < g_ct_n; i++) {
                        if (!strcmp(g_ct[i], word) && g_cid[i] && g_cid[i]->data) {
                            found = i;
                            break;
                        }
                    }
                    if (found >= 0) idx = found;
                }
            }
            int ok = 0;
            if (word && fn && sid && idx >= 0 && idx < g_ct_n &&
                g_cid[idx] && g_cid[idx]->data && strcmp(g_ct[idx], word) == 0) {
                ok = ((unsigned char (*)(void *, void *, long, void *, void *, unsigned char))fn)(
                    g_env, NULL, sid, str_obj(g_ct[idx]), g_cid[idx], 0) != 0;
                fprintf(stderr, "[daemon] add_word_to_user_block_list idx=%ld word=\"%s\" ok=%d\n",
                        idx, g_ct[idx], ok);
                if (ok) blacklist_add_display((int)idx);
            } else {
                fprintf(stderr, "[daemon] add_word_to_user_block_list invalid idx=%ld word_len=%zu fn=%p sid=%ld\n",
                        idx, word ? strlen(word) : 0, fn, sid);
            }
            free(word);
            proto_printf(ok ? "OK\n" : "NO\n");
            fflush(NULL);
            continue;
        }
        /* CI <input>：取匹配当前输入的云端 ProcessInput（type=2）结果并并入候选。 */
        if (!strncmp(line, "CI ", 3) || !strcmp(line, "CI")) {
            const char *want = strlen(line) > 3 ? line + 3 : "";
            int added = daemon_append_cloud_input(sym_cg, sym_dci, want);
            fprintf(stderr, "[daemon] cloud input updated=%d total=%d input=\"%s\"\n",
                    added, g_ct_n, want);
            if (added > 0) daemon_reply_cands(g_ct_n, spans);
            else proto_printf("UNCHANGED\n");
            fflush(NULL);
            continue;
        }
        /* CA：取晚到的云端联想结果并追加到当前联想候选缓存；无新增返回 UNCHANGED。 */
        if (!strcmp(line, "CA")) {
            int added = daemon_append_cloud_cands(sym_cg, sym_dci);
            fprintf(stderr, "[daemon] cloud association updated=%d total=%d\n", added, g_ct_n);
            if (added > 0) daemon_reply_cands(g_ct_n, spans);
            else proto_printf("UNCHANGED\n");
            fflush(NULL);
            continue;
        }
        /* EV <mode> <input>：取队列中匹配的候选事件（事件推送后的同步读取，不等待）。 */
        if (!strncmp(line, "EV ", 3)) {
            int mode = line[3] - '0';
            if (mode < 0 || mode > 2) mode = 0;
            const char *want = (strlen(line) > 5) ? line + 5 : "";
            long it = daemon_take_queued(want, mode, sym_dci);
            int got = it ? daemon_fetch_cands_local(sym_cg, sym_dci, it, strlen(want), 0) : -1;
            if (got > 0) daemon_reply_cands(got, spans);
            else proto_printf("UNCHANGED\n");
            fflush(NULL);
            continue;
        }
        /* DL <n>：官方退格 drop_last(session, n, NULL)，会话/上下文/hint 保留。 */
        if (!strncmp(line, "DL ", 3)) {
            int drop_n = atoi(line + 3);
            if (drop_n <= 0) drop_n = 1;
            if (!sym_dl || !sid) { proto_printf("ERR\n"); fflush(NULL); continue; }
            daemon_drop_events(sym_dci);
            daemon_drop_cloud_events(sym_dci);
            int ok = ((int (*)(void *, void *, long, int, void *))sym_dl)
                         (g_env, NULL, sid, drop_n, NULL);
            if (sent_known) {
                if ((size_t)drop_n <= sent_n) { sent_n -= (size_t)drop_n; sent[sent_n] = 0; }
                else { sent_n = 0; sent[0] = 0; sent_known = 0; }
            }
            fprintf(stderr, "[daemon] drop_last n=%d ok=%d remaining=%zu\n",
                    drop_n, ok, sent_n);
            if (!ok) { proto_printf("ERR\n"); fflush(NULL); continue; }
            int pfound = 0;
            long it = daemon_wait_first(2500, sym_dci, &pfound);
            if (it && g_last_input[0]) {
                /* 以引擎事件给出的 pending input 重同步已送字母：drop_last 可能
                 * 删除的是已转换段/hint 而不是字母（PinyinV2 DropLast 语义）。 */
                resync_sent(sent, &sent_n, &sent_known, g_last_input, t9_mode);
            }
            int got = it ? daemon_fetch_cands_local(sym_cg, sym_dci, it, sent_n, 0) : -1;
            fprintf(stderr, "[daemon] drop_last candidates=%d found=%d input=\"%s\"\n",
                    got, pfound, it ? g_last_input : "");
            daemon_reply_cands(got, spans);
            continue;
        }
        if ((line[0] == 'L' || line[0] == 'B') && line[1] == ' ') {
            /* L 单键兼容；B 可带多个字母，只在末尾取一次候选。
             * 引擎跟不上时管道里会积压多条 B：一并送入，只对最后一条回复候选，
             * 之前的各回复 SKIP（一问一答的配对不变）。 */
            static char keys[sizeof line];
            snprintf(keys, sizeof keys, "%s", line + 2);
            int skipped = 0;
            if (line[0] == 'B') {
                static char next[sizeof line];
                while (strlen(keys) + 64 < sizeof keys && cmd_next_is_batch() &&
                       cmd_read(next, sizeof next, 0)) {
                    strncat(keys, next + 2, sizeof keys - strlen(keys) - 1);
                    skipped++;
                }
                if (skipped) fprintf(stderr, "[daemon] coalesced %d queued batches\n", skipped + 1);
            }
            if (!*keys || !sid) {
                for (int i = 0; i < skipped; i++) proto_printf("SKIP\n");
                proto_printf("EMPTY\n"); fflush(NULL); continue;
            }
            clear_syllables();
            t9_mode = 0;
            daemon_drop_events(sym_dci);
            daemon_drop_cloud_events(sym_dci);
            reg_sweep();   /* 安全点：回收宽限期外的假 JNI 对象 */
            for (const char *p = keys; *p; ++p) {
                char key[2] = {*p, '\0'};
                daemon_key(sym_pi, sid, 'd', key);
                daemon_key(sym_pi, sid, 'u', key);   /* d→u 紧跟, 引擎按序处理 */
                if (sent_known && sent_n + 1 < sizeof sent) { sent[sent_n++] = *p; sent[sent_n] = 0; }
                else sent_known = 0;
                if (line[0] == 'L') break;
            }

            int exact = 0;
            long it;
            if (sent_known) {
                it = daemon_wait_cand(sent, 2500, sym_dci, &exact);
            } else {
                int found = 0;
                it = daemon_wait_first(2500, sym_dci, &found);
            }
            int got = it ? daemon_fetch_cands_local(sym_cg, sym_dci, it, sent_n, 1) : -1;
            fprintf(stderr, "[daemon] input batch chars=%zu composition_len=%zu callbacks=%lu exact=%d iterator=%#lx candidates=%d\n",
                    strlen(keys), sent_n, g_cand_callback_count, exact, it, got);
            for (int i = 0; i < skipped; i++) proto_printf("SKIP\n");
            daemon_reply_cands(got, spans);
            if (sym_gc && gc_every && ++since_gc >= gc_every) {
                sym_gc(g_env, NULL);   /* 安全点：回收引擎内部会话垃圾 */
                since_gc = 0;
            }
            continue;
        }
        if (!strcmp(line, "SEP")) {   /* 分词键：向引擎送官方 process_input "u '"（不改已送字母/数字） */
            if (!sid) { proto_printf("ERR\n"); fflush(NULL); continue; }
            clear_syllables();
            daemon_drop_events(sym_dci);
            daemon_drop_cloud_events(sym_dci);
            daemon_key(sym_pi, sid, 'u', "'");
            int sexact = 0;
            long sit;
            if (sent_known) {
                if (t9_mode) {
                    g_t9_pattern = sent;
                    sit = daemon_wait_cand(sent, 2500, sym_dci, &sexact);
                    g_t9_pattern = NULL;
                } else {
                    sit = daemon_wait_cand(sent, 2500, sym_dci, &sexact);
                }
            } else {
                int found = 0;
                sit = daemon_wait_first(2500, sym_dci, &found);
            }
            int sgot = sit ? daemon_fetch_cands_local(sym_cg, sym_dci, sit, sent_n, 0) : -1;
            fprintf(stderr, "[daemon] separator input=\"%s\" exact=%d candidates=%d\n",
                    g_last_input, sexact, sgot);
            if (sgot > 0) daemon_reply_cands(sgot, spans);
            else proto_printf("EMPTY\n");
            fflush(NULL);
            continue;
        }
        /* S <rank> 选词。spans 模式下若候选只覆盖前缀，引擎保留剩余拼音并重新搜索：
         * 回复剩余部分的 CAND/EMPTY；整段上屏仍回复 OK。 */
        if (line[0] == 'S' && line[1] != 'Y') {
            int idx = atoi(line + 1);
            int count=g_ct_n;
            JBytes *chosen_id=idx>=0 && idx<count?g_cid[idx]:NULL;
            int chosen_cover=idx>=0 && idx<count?g_ccover[idx]:0;
            g_native_version=0;
            void (*reset_cloud)(void)=dlsym(RTLD_DEFAULT,"wetype_cloud_reset");if(reset_cloud)reset_cloud();
            fprintf(stderr, "[daemon] select index=%d candidate_count=%d\n", idx, g_ct_n);
            if (idx < 0 || idx >= count || !chosen_id || !chosen_id->data) { proto_printf("ERR\n"); fflush(NULL); continue; }
            reg_sweep();
            daemon_drop_events(sym_dci);
            daemon_drop_cloud_events(sym_dci);
            daemon_reset_input_caches();
            /* 普通候选点击的 suffix 传 null（官方 Z.java 点击路径同样传 null），
             * 引擎把已选词记为已转换段并保留剩余待输入拼音；候选事件会同时
             * 带回 PendingSelectedText(已选词)+剩余拼音的 cover 坐标。 */
            daemon_call_select(sym_sc, sid, idx);
            const int cover = chosen_cover;
            const int partial = spans && sent_known && cover > 0 && (size_t)cover < sent_n;
            if (!partial) {
                sent_n = 0; sent[0] = 0; sent_known = 0;   /* 剩余串未知，按静默回退 */
                proto_printf("OK\n");
                fflush(NULL);
                continue;
            }
            sent_n -= (size_t)cover;
            memmove(sent, sent + cover, sent_n + 1);
            /* 引擎在 select_candidate（带 suffix=剩余输入）后通过回调推送剩余
             * 输入的候选事件（与官方客户端相同）。直接等该事件并按剩余字母
             * 换算 cover，会话内保留已选段上下文。 */
            int pfound = 0;
            long pit = daemon_wait_first(2500, sym_dci, &pfound);
            int pgot = pit ? daemon_fetch_cands_local(sym_cg, sym_dci, pit, sent_n, 0) : -1;
            fprintf(stderr, "[daemon] partial select cover=%d rest_len=%zu candidates=%d found=%d\n",
                    cover, sent_n, pgot, pfound);
            if (pgot > 0) daemon_reply_cands(pgot, spans);
            else proto_printf("PARTIAL\n");
            fflush(NULL);
            continue;
        }
        if (!strncmp(line, "SYL ", 4)) {   /* 左侧音节选择提示，等待重算的候选 */
            int idx = atoi(line + 4);
            char hex[160], syl[64];
            hex[0] = syl[0] = 0;
            pthread_mutex_lock(&g_syll_mu);
            if (idx >= 0 && idx < g_syll_n) {
                snprintf(hex, sizeof hex, "%s", g_syll_ids[idx]);
                snprintf(syl, sizeof syl, "%s", g_syll_opts[idx]);
            }
            pthread_mutex_unlock(&g_syll_mu);
            if (!hex[0]) {
                fprintf(stderr, "[daemon] SYL idx=%d no syllable id (n=%d)\n", idx, g_syll_n);
                proto_printf("ERR\n"); fflush(NULL); continue;
            }
            unsigned char buf[64];
            int len = 0;
            for (int i = 0; hex[i] && hex[i + 1] && len < 64; i += 2) {
                int hi = hexv(hex[i]), lo = hexv(hex[i + 1]);
                if (hi < 0 || lo < 0) break;
                buf[len++] = (unsigned char)((hi << 4) | lo);
            }
            void *fn = dlsym(h, "_Z25session_set_syllable_hintP7_JNIEnvP8_jobjectlP11_jbyteArrayiP8_jstringS4_");
            if (!fn) fn = dlsym(h, "session_set_syllable_hint");
            JBytes *jb = NULL;
            if (fn && len > 0) {
                jb = malloc(sizeof(JBytes));
                if (jb) {
                    jb->magic = JB_MAGIC;
                    jb->len = len;
                    jb->data = malloc(len);
                    if (jb->data) { memcpy(jb->data, buf, len); reg_add(jb, R_JBYTES); }
                    else { free(jb); jb = NULL; }
                }
            }
            if (jb) {
                daemon_drop_events(sym_dci);
                daemon_drop_cloud_events(sym_dci);
                reg_sweep();
                ((void (*)(void *, void *, long, void *, int, void *, void *))fn)(
                    g_env, NULL, sid, jb, len, str_obj(syl), NULL);
                /* 音节提示会改写引擎当前 pending input（例如 ceshi -> cesui），
                 * 因此不能用旧 sent 精确匹配；drop 旧事件后等当前会话首个新事件，
                 * 并把事件带回的输入串重同步到 sent（T9 转回数字串）。 */
                int found = 0;
                long it = daemon_wait_first(900, sym_dci, &found);
                if (it && g_last_input[0]) {
                    resync_sent(sent, &sent_n, &sent_known, g_last_input, t9_mode);
                }
                int got = it ? daemon_fetch_cands_local(sym_cg, sym_dci, it, sent_n, 0) : -1;
                fprintf(stderr, "[daemon] syllable hint idx=%d syl=%s len=%d candidates=%d found=%d input=\"%s\"\n",
                        idx, syl, len, got, found, it ? g_last_input : "");
                if (got > 0) daemon_reply_cands(got, spans);
                else proto_printf("UNCHANGED\n");
            } else {
                proto_printf("ERR\n");
            }
            fflush(NULL);
            continue;
        }
        if (!strncmp(line, "APP ", 4)) {   /* 官方 SessionConfig 应用/字段上下文：hex(app_name) scene return_key_type [hex(hint) [input_type]] */
            char *q = line + 4;
            char *tok[5] = {0};
            int nt = 0;
            while (nt < 5) {
                while (*q == ' ' || *q == '\t') q++;
                if (!*q) break;
                tok[nt++] = q;
                while (*q && *q != ' ' && *q != '\t') q++;
                if (*q) *q++ = 0;
            }
            if (nt < 3) { proto_printf("ERR\n"); fflush(NULL); continue; }
            char *name = hex_to_alloc(tok[0]);
            if (!name) { proto_printf("ERR\n"); fflush(NULL); continue; }
            char *hint = nt >= 4 ? hex_to_alloc(tok[3]) : strdup("");
            if (!hint) { free(name); proto_printf("ERR\n"); fflush(NULL); continue; }
            snprintf(g_app_name, sizeof g_app_name, "%s", name);
            snprintf(g_place_holder, sizeof g_place_holder, "%s", hint);
            free(name);
            free(hint);
            int scene = atoi(tok[1]);
            int ret = atoi(tok[2]);
            int input_type = nt >= 5 ? atoi(tok[4]) : 0;
            g_input_type = input_type;
            int cls = input_type & 0xF;
            g_numeric_keyboard = (cls == 2 || cls == 3 || cls == 4) ? 1 : 0;
            obj_set(&g_sesscfg, "app_name", 's', g_app_name);
            obj_set(&g_sesscfg, "app_scene", 'i', (void *)(long)scene);
            obj_set(&g_sesscfg, "return_key_type", 'i', (void *)(long)ret);
            obj_set(&g_sesscfg, "text_place_holder", 's', g_place_holder);
            apply_plus_config();
            apply_aux_config();
            int special = is_special_keyboard_input();
            fprintf(stderr,
                    "[daemon] session_profile app=\"%s\" scene=%d return_key_type=%d hint=%zu "
                    "input_type=%d numeric=%d special=%d cloud_search=%d cloud_ml=%d "
                    "cloud_correct=%d text_rec=%d local_correct=%d safe_mode=%d\n",
                    g_app_name, scene, ret, strlen(g_place_holder), input_type, g_numeric_keyboard,
                    special, g_plus_mode && g_smart_spelling && !special,
                    g_plus_mode && (g_smart_spelling || g_emoji || g_kaomoji) && !special,
                    g_plus_mode && g_spelling_correct && !special,
                    g_plus_mode && g_association && !special,
                    !g_plus_mode && g_spelling_correct, !g_plus_mode);
            proto_printf("OK\n");
            fflush(NULL);
            continue;
        }
        if (!strncmp(line, "TC ", 3)) {   /* 官方 set_text_around_cursor：reason before on after clipboard（UTF-8 hex） */
            char *q = line + 3;
            char *endp = NULL;
            long reason = strtol(q, &endp, 10);
            if (endp == q) { proto_printf("ERR\n"); fflush(NULL); continue; }
            char *tok[4] = {0};
            int nt = 0;
            q = endp;
            while (nt < 4) {
                while (*q == ' ' || *q == '\t') q++;
                if (!*q) break;
                tok[nt++] = q;
                while (*q && *q != ' ' && *q != '\t') q++;
                if (*q) *q++ = 0;
            }
            if (nt < 4) { proto_printf("ERR\n"); fflush(NULL); continue; }
            char *b = hex_to_alloc(tok[0]);
            char *o = hex_to_alloc(tok[1]);
            char *a = hex_to_alloc(tok[2]);
            char *c = hex_to_alloc(tok[3]);
            if (!b || !o || !a || !c) {
                free(b); free(o); free(a); free(c);
                proto_printf("ERR\n"); fflush(NULL); continue;
            }
            if (!g_tac_valid) {
                memset(&g_tac, 0, sizeof g_tac);
                g_tac.magic = JO_MAGIC;
                g_tac.cls = "com/tencent/wxhld/info/TextAroundCursor";
            }
            obj_setf(&g_tac, "before", 's', b, 1);
            obj_setf(&g_tac, "on", 's', o, 1);
            obj_setf(&g_tac, "after", 's', a, 1);
            obj_setf(&g_tac, "clipboard", 's', c, 1);
            obj_set(&g_tac, "extraInfo", 'o', NULL);
            g_tac_valid = 1;
            g_tac_reason = (int)reason;
            daemon_apply_context(h, sid);
            proto_printf("OK\n");
            fflush(NULL);
            continue;
        }
        if (!strncmp(line, "KB ", 3)) {   /* 下一次 C 建会话时的 keyboard_type */
            g_keyboard_type = atoi(line + 3);
            obj_set(&g_sesscfg, "keyboard_type", 'i', (void *)(long)g_keyboard_type);
            apply_session_host_flags();
            fprintf(stderr, "[daemon] keyboard_type=%s\n", line + 3);
            proto_printf("OK\n"); fflush(NULL);
            continue;
        }
        if (!strncmp(line, "HOST ", 5)) {   /* 宿主 UI 状态：customPhrase requestAi customEmoji altKb hwKb largeScreen */
            int cp = 0, ra = 0, ce = 0, ak = 0, hk = 0, ls = 0;
            if (sscanf(line + 5, "%d %d %d %d %d %d",
                       &cp, &ra, &ce, &ak, &hk, &ls) == 6) {
                g_host_custom_phrase = cp != 0;
                g_host_request_ai = ra != 0;
                g_host_custom_emoji = ce != 0;
                g_host_alt_kb = ak != 0;
                g_host_hardware_kb = hk != 0;
                g_host_large_screen = ls != 0;
                apply_session_host_flags();
                fprintf(stderr,
                        "[daemon] host_state customPhrase=%d requestAi=%d customEmoji=%d "
                        "altKb=%d hwKb=%d largeScreen=%d\n",
                        cp, ra, ce, ak, hk, ls);
                proto_printf("OK\n");
            } else {
                proto_printf("ERR\n");
            }
            fflush(NULL);
            continue;
        }
        if (line[0] == 'T' && line[1] == ' ') {   /* T9：按数字串送键（'2'..'9' 对应字母组） */
            const char *digits = line + 2;
            clear_syllables();
            t9_mode = 1;
            daemon_drop_events(sym_dci);
            daemon_drop_cloud_events(sym_dci);
            for (const char *p2 = digits; *p2; ++p2) {
                const char *grp = t9_group(*p2);
                if (!grp) continue;
                daemon_key(sym_pi, sid, 'd', grp);
                daemon_key(sym_pi, sid, 'u', grp);
                if (sent_known && sent_n + 1 < sizeof sent) { sent[sent_n++] = *p2; sent[sent_n] = 0; }
                else sent_known = 0;
            }
            g_t9_pattern = sent_known ? sent : NULL;
            int texact = 0;
            long tit;
            if (sent_known) {
                tit = daemon_wait_cand(sent, 2500, sym_dci, &texact);
            } else {
                int found = 0;
                tit = daemon_wait_first(2500, sym_dci, &found);
            }
            g_t9_pattern = NULL;
            int tgot = tit ? daemon_fetch_cands_local(sym_cg, sym_dci, tit, sent_n, 1) : -1;
            fprintf(stderr, "[daemon] t9 input=%s candidates=%d\n", digits, tgot);
            daemon_reply_cands(tgot, spans);
            continue;
        }
        if (!strncmp(line, "NL ", 3)) {   /* 引擎网络登录（真实 libime_net） */
            int ok = harness_net_login(h, line + 3);
            fprintf(stderr, "[net] NL login_ok=%d\n", ok);
            proto_printf("OK %d\n", ok); fflush(NULL);
            continue;
        }
        if (!strcmp(line, "A")) {   /* 选词后的联想候选：先触发再等引擎异步投递 */
            daemon_reset_input_caches();
            daemon_drop_events(sym_dci);   /* 丢掉 select 触发的旧候选事件，只取本次联想结果 */
            void *sequel = dlsym(h, "_Z22get_most_likely_sequelP7_JNIEnvP8_jobjectl");
            if (!sequel) sequel = dlsym(h, "wxime_get_most_likely_sequel");
            if (sequel) ((void (*)(void *, void *, long))sequel)(g_env, NULL, sid);
            int found = 0;
            long it = daemon_wait_first(600, sym_dci, &found);
            int got = it ? daemon_fetch_cands(sym_cg, sym_dci, it, sent_n, 0) : -1;
            int cloud_added = daemon_append_cloud_cands(sym_cg, sym_dci);
            if (g_ct_n > 0) got = g_ct_n;
            fprintf(stderr, "[daemon] association candidates=%d found=%d cloud_updated=%d total=%d\n",
                    got, found, cloud_added, g_ct_n);
            daemon_reply_cands(got, spans);
            continue;
        }
        /* WS / WD：官方预热入口。微信客户端在会话创建成功后台回调里调用
         * EngineCallImpl.M0 → WxhldApi.warm_up_session(sessionId)
         * (engine/b.java:1505-1506) 与 WxhldApi.warm_up_dict()，不再送键/选词/
         * 重建会话。 */
        if (!strcmp(line, "WS")) {
            void *fn = dlsym(h, "_Z15warm_up_sessionP7_JNIEnvP8_jobjectl");
            if (!fn) fn = dlsym(h, "warm_up_session");
            long t0 = mono_ms();
            int ok = 0;
            if (fn && sid) ok = (int)((long (*)(void *, void *, long))fn)(g_env, NULL, sid);
            last_warm_ms = mono_ms();
            fprintf(stderr, "[daemon] warm_up_session ok=%d ms=%ld\n", ok, last_warm_ms - t0);
            proto_printf("OK %d\n", ok);
            fflush(NULL);
            continue;
        }
        if (!strcmp(line, "WD")) {
            void *fn = dlsym(h, "_Z12warm_up_dictP7_JNIEnvP7_jclass");
            if (!fn) fn = dlsym(h, "warm_up_dict");
            long t0 = mono_ms();
            if (fn) ((void (*)(void *, void *))fn)(g_env, NULL);
            fprintf(stderr, "[daemon] warm_up_dict fn=%p ms=%ld\n", fn, mono_ms() - t0);
            proto_printf("OK\n");
            fflush(NULL);
            continue;
        }
        if (!strcmp(line, "C") && sym_cs && sym_ds) {      /* C 清空输入（重建会话） */
            fprintf(stderr, "[daemon] reset begin old_session=%ld iterator=%#lx\n", sid, g_cur_it);
            g_native_version=0;
            void (*reset_cloud)(void)=dlsym(RTLD_DEFAULT,"wetype_cloud_reset");if(reset_cloud)reset_cloud();
            daemon_drop_events(sym_dci);
            daemon_drop_cloud_events(sym_dci);
            reg_sweep();   /* 安全点：清空输入后回收全部临时对象 */
            cid_copies_clear();
            g_ct_n = 0;
            g_cpinyin[0][0] = 0;
            daemon_reset_input_caches();
            if (g_cur_it && sym_dci) { ((void (*)(void *, void *, long))sym_dci)(g_env, NULL, g_cur_it); g_cur_it = 0; }
            ((void (*)(void *, void *, long))sym_ds)(g_env, NULL, sid);
            sid = daemon_new_session(sym_cs);g_active_sid=sid;
            daemon_apply_context(h, sid);
            g_ct_n = 0; g_last_iterator = 0;
            sent_n = 0; sent[0] = 0; sent_known = 1;
            t9_mode = 0;
            if (sid && mono_ms() - last_warm_ms >= 30000) {
                void *warm = dlsym(h, "_Z15warm_up_sessionP7_JNIEnvP8_jobjectl");
                if (warm) {
                    ((long (*)(void *, void *, long))warm)(g_env, NULL, sid);
                    last_warm_ms = mono_ms();
                }
            }
            fprintf(stderr, "[daemon] reset end new_session=%ld\n", sid);
            since_gc = 0;
            proto_printf("OK\n");
            fflush(NULL);
            continue;
        }
        proto_printf("ERR\n");
        fflush(NULL);
    }
    
    daemon_drop_cloud_events(sym_dci);
    if (g_cur_it && sym_dci) ((void (*)(void *, void *, long))sym_dci)(g_env, NULL, g_cur_it);
    daemon_reset_input_caches();
    cid_copies_clear();
    if (sid > 0 && sym_ds) {   /* 销毁会话促使引擎落盘用户词库 */
        ((void (*)(void *, void *, long))sym_ds)(g_env, NULL, sid);
        usleep(300000);
    }
    proto_printf("BYE\n");
    fflush(NULL);
    if (gwt_embedded) return;
    _exit(0);
}


/* Engine network login through the official libime_net stack. */
static int harness_net_login(void *h, const char *device_code) {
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
    obj_set(&ni, "deviceCode", 's', device_code && *device_code ? device_code : "gboardwetype");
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
