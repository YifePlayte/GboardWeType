#define _GNU_SOURCE
#include "jinterop_internal.h"

/* ---------- daemon：候选缓存与会话管理 ---------- */
/* 对齐微信 i0.T1(boolean preFetch)：
 *   hardware.i.b() -> 36；
 *   alternative words keyboard (t.r) 或大屏 T9/双拼/笔画 -> 36；
 *   其余：普通首屏/逐批 10，大屏 16；预取(preFetch=true) 普通 26，大屏 20。 */
int daemon_batch_size(int pre_fetch) {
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
char g_ct[MAX_CAND][256];   /* 候选文本 */
char g_cpinyin[MAX_CAND][256]; /* 候选输入音节串（candidateInfos 里的 syllable） */
static unsigned char *g_cid_buf[MAX_CAND];   /* 候选 id 副本（引擎的 id JBytes 会被回收） */
static JBytes g_cid_obj[MAX_CAND];  /* 包在副本外的 JBytes，select_candidate 用 */
JBytes *g_cid[MAX_CAND];    /* 指向 g_cid_obj[i]，无 id 则 NULL */
int g_ccover[MAX_CAND];     /* 候选覆盖的输入字母数（换算后） */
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

CandCache g_local_cache;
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

int g_ct_n = 0;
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
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == ';') letters++;
    }
    if (letters > (int)total_letters) letters = (int)total_letters;
    return letters;
}
long g_cur_it = 0;          /* 当前 iterator（上一轮取过候选后保留） */

void cid_copies_clear(void) {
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

void daemon_reset_input_caches(void) {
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
void blacklist_add_display(int idx) {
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
            if ((c >= 'a' && c <= 'z') || c == ';') plain[pn++] = c;
            else if (c >= 'A' && c <= 'Z') plain[pn++] = (char)(c + 32);
        }
        plain[pn] = 0;
        if (!g_last_input[0] || !strcmp(plain, g_last_input)) {
            char clean[512];
            size_t cn = 0;
            int sep = 0;
            for (const unsigned char *q = (const unsigned char *)pend; *q; q++) {
                if (*q >= 0x80) continue;
                if ((*q >= 'a' && *q <= 'z') || (*q >= 'A' && *q <= 'Z') || *q == ';') {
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

int daemon_fetch_cands(void *sym_cg, void *sym_dci, long it,
                              size_t total_letters, int first_page) {
    return daemon_fetch_cands_ex(sym_cg, sym_dci, it, total_letters, first_page, 0);
}

int daemon_fetch_cands_local(void *sym_cg, void *sym_dci, long it,
                                    size_t total_letters, int first_page) {
    return daemon_fetch_cands_ex(sym_cg, sym_dci, it, total_letters, first_page, 1);
}

/* 按微信式按需增量取候选：每次只向 iterator 要 want 个（默认由 MORE n 给）。
 * 本地缓存独立累加；若云端已合并，仅把新增本地候选追加到展示尾部，
 * 保持已有展示下标稳定，不丢云端合并前已经取到的本地前 10。 */
int daemon_fetch_more(void *sym_cg, void *sym_dci, size_t total_letters, int want) {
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
void daemon_drop_events(void *sym_dci) {
    CandEvent evs[CAND_QUEUE];
    pthread_mutex_lock(&g_cand_mu);
    int n = cand_queue_take_all_locked(g_cand_q, &g_cand_qn, evs, CAND_QUEUE);
    pthread_mutex_unlock(&g_cand_mu);
    for (int i = 0; i < n; i++) daemon_free_it(sym_dci, evs[i].it);
    if (n) fprintf(stderr, "[daemon] dropped %d late candidate events\n", n);
}

/* 释放尚未读取的云端结果 iterator（输入变化/会话重建/退出时调用）。 */
void daemon_drop_cloud_events(void *sym_dci) {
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
int daemon_append_cloud_cands(void *sym_cg, void *sym_dci) {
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
int daemon_append_cloud_input(void *sym_cg, void *sym_dci,
                                     const char *want_input) {
    if (!sym_cg || !want_input || !*want_input) return 0;
    size_t total_letters = 0;
    for (const char *p = want_input; *p; p++) {
        if ((*p >= 'a' && *p <= 'z') || (*p >= 'A' && *p <= 'Z') ||
            (*p >= '0' && *p <= '9') || *p == ';')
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

long mono_ms(void) {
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
static int input_suffix_either(const char *a, const char *b) {
    if (!a || !b || !*a || !*b) return 0;
    size_t la = strlen(a), lb = strlen(b);
    if (la <= lb) return strcmp(b + (lb - la), a) == 0;
    return strcmp(a + (la - lb), b) == 0;
}

long daemon_wait_cand(const char *expected, int timeout_ms,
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
            int n = cand_queue_take_all_locked(g_cand_q, &g_cand_qn, evs, CAND_QUEUE);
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
                         (input_suffix_either(expected, evs[i].input) ||
                          (!strcmp(evs[i].input, expected)) ||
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
long daemon_wait_first(int timeout_ms, void *sym_dci, int *found) {
    const long t0 = mono_ms();
    *found = 0;
    pthread_mutex_lock(&g_cand_mu);
    for (;;) {
        if (g_cand_qn) {
            CandEvent evs[CAND_QUEUE];
            int n = cand_queue_take_all_locked(g_cand_q, &g_cand_qn, evs, CAND_QUEUE);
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
void resync_sent(char *sent, size_t *sent_n, int *sent_known,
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

/* 事件输入串是否对应当前已送按键。26 键允许事件带回带旧前缀的
 * PendingInput（前缀必须完整、末尾等于当前输入），T9 仍按按键组匹配。 */
static int event_matches_input(const CandEvent *ev, const char *want, int mode) {
    if (!ev || ev->sid != g_active_sid) return 0;
    if (mode == 2) return 1;
    if (!ev->known) return 0;
    if (mode == 1)
        return want && want[0] && t9_pattern_matches(want, ev->input);
    size_t wl = want ? strlen(want) : 0;
    size_t il = strlen(ev->input);
    if (wl == 0 || il < wl) return 0;
    return strcmp(ev->input + (il - wl), want) == 0;
}

/* 取队列中与 want 匹配的最新候选事件（不等待）。
 * mode 0 = 输入串精确/后缀匹配；1 = T9 按键组匹配；2 = 任取当前会话最新事件。 */
long daemon_take_queued(const char *want, int mode, void *sym_dci) {
    CandEvent evs[CAND_QUEUE];
    pthread_mutex_lock(&g_cand_mu);
    int n = cand_queue_take_all_locked(g_cand_q, &g_cand_qn, evs, CAND_QUEUE);
    pthread_mutex_unlock(&g_cand_mu);
    long chosen = 0;
    for (int i = 0; i < n; i++) {
        if (!event_matches_input(&evs[i], want, mode)) {
            daemon_free_it(sym_dci, evs[i].it);
            continue;
        }
        if (chosen) daemon_free_it(sym_dci, chosen);
        chosen = evs[i].it;
        g_local_cand_type = evs[i].type;
        g_native_version = evs[i].version;
        memcpy(g_fetch_internal, evs[i].internal, sizeof g_fetch_internal);
        set_last_input(evs[i].known ? evs[i].input : "");
    }
    return chosen;
}

/* 等待队列中出现与输入匹配的候选事件；仅用于提交/选择前的屏障，不用于逐键输入。 */
long daemon_wait_queued(const char *want, int mode, int timeout_ms, void *sym_dci) {
    const long t0 = mono_ms();
    long chosen = 0;
    pthread_mutex_lock(&g_cand_mu);
    for (;;) {
        if (g_cand_qn) {
            CandEvent evs[CAND_QUEUE];
            int n = cand_queue_take_all_locked(g_cand_q, &g_cand_qn, evs, CAND_QUEUE);
            pthread_mutex_unlock(&g_cand_mu);
            for (int i = 0; i < n; i++) {
                if (!event_matches_input(&evs[i], want, mode)) {
                    daemon_free_it(sym_dci, evs[i].it);
                    continue;
                }
                if (chosen) daemon_free_it(sym_dci, chosen);
                chosen = evs[i].it;
                g_local_cand_type = evs[i].type;
                g_native_version = evs[i].version;
                memcpy(g_fetch_internal, evs[i].internal, sizeof g_fetch_internal);
                set_last_input(evs[i].known ? evs[i].input : "");
            }
            if (chosen) return chosen;
            pthread_mutex_lock(&g_cand_mu);
            continue;
        }
        long now = mono_ms();
        if (now >= t0 + timeout_ms) {
            pthread_mutex_unlock(&g_cand_mu);
            return 0;
        }
        struct timespec ts;
        clock_gettime(CLOCK_REALTIME, &ts);
        long wait = t0 + timeout_ms - now;
        ts.tv_sec += wait / 1000;
        ts.tv_nsec += (wait % 1000) * 1000000L;
        if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }
        pthread_cond_timedwait(&g_cand_cv, &g_cand_mu, &ts);
    }
}

/* 输入一个键：op='d'/'u' */
void daemon_key(void *sym_pi, long sid, char op, const char *payload) {
    static char buf[64];
    snprintf(buf, sizeof buf, "%c %s", op, payload);
    JObj in; memset(&in, 0, sizeof in); in.cls = "java/lang/String";
    obj_set(&in, ".str", 's', buf);
    ((int (*)(void *, void *, long, void *, void *))sym_pi)(g_env, NULL, sid, &in, NULL);
}

/* create_session 已注册 JNI listener，daemon 不需要额外的 native 探针。 */
long daemon_new_session(void *sym_cs) {
    g_local_cand_type = 0;
    blacklist_clear();
    apply_plus_config();
    apply_aux_config();
    return ((long (*)(void *, void *, void *))sym_cs)(g_env, NULL, &g_sesscfg);
}

/* 回复候选行。spans 模式下每项为 "@C<覆盖字母数>:<文本>"，供前端部分选词。 */
void daemon_reply_cands(int got, int spans) {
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
void daemon_call_select(void *sym_sc, long sid, int idx) {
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

