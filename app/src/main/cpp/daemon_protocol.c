#define _GNU_SOURCE
#include "jinterop_internal.h"

void run_daemon(void *h, long sid) {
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
        /* EV <mode> <input>：取队列中匹配的候选事件（事件推送后的同步读取，不等待）。
         * 与旧同步逐键 B/T 一致只取首页，保留 iterator 供分页/云端合并，
         * 不能全量拉取（4.0.5 下会一次构建上千候选并拖慢输入/刷屏日志）。 */
        if (!strncmp(line, "EV ", 3)) {
            int mode = line[3] - '0';
            if (mode < 0 || mode > 2) mode = 0;
            const char *want = (strlen(line) > 5) ? line + 5 : "";
            long it = daemon_take_queued(want, mode, sym_dci);
            int got = it ? daemon_fetch_cands_local(sym_cg, sym_dci, it, strlen(want), 1) : -1;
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
        /* EW <mode> <input>：提交/选择前的屏障，等待匹配的候选事件（仅 800ms 兜底）。
         * 普通逐键输入走异步 BI/TI，不会用到这里的等待。 */
        if (!strncmp(line, "EW ", 3)) {
            int mode = line[3] - '0';
            if (mode < 0 || mode > 2) mode = 0;
            const char *want = (strlen(line) > 5) ? line + 5 : "";
            long it = daemon_wait_queued(want, mode, 800, sym_dci);
            int got = it ? daemon_fetch_cands_local(sym_cg, sym_dci, it, strlen(want), 1) : -1;
            fprintf(stderr, "[daemon] await input=\"%s\" mode=%d found=%d candidates=%d\n",
                    want, mode, it != 0, got);
            if (got > 0) daemon_reply_cands(got, spans);
            else proto_printf("UNCHANGED\n");
            fflush(NULL);
            continue;
        }
        /* BI/TI：异步送键，只喂引擎，不等待候选、不写协议回复。
         * 候选事件由 probe_listener 推送到宿主线程，再由 EV 读取。 */
        if (!strncmp(line, "BI ", 3) || !strncmp(line, "TI ", 3)) {
            int is_t9 = line[0] == 'T';
            const char *keys = line + 3;
            if (!sid || !*keys) continue;
            clear_syllables();
            t9_mode = is_t9 ? 1 : 0;
            daemon_drop_events(sym_dci);
            daemon_drop_cloud_events(sym_dci);
            reg_sweep();
            for (const char *p = keys; *p; ++p) {
                if (is_t9) {
                    const char *grp = t9_group(*p);
                    if (!grp) continue;
                    daemon_key(sym_pi, sid, 'd', grp);
                    daemon_key(sym_pi, sid, 'u', grp);
                } else {
                    char key[2] = {*p, '\0'};
                    daemon_key(sym_pi, sid, 'd', key);
                    daemon_key(sym_pi, sid, 'u', key);
                }
                if (sent_known && sent_n + 1 < sizeof sent) {
                    sent[sent_n++] = *p;
                    sent[sent_n] = 0;
                } else {
                    sent_known = 0;
                }
            }
            fprintf(stderr, "[daemon] async %s input chars=%zu sent=\"%s\"\n",
                    is_t9 ? "t9" : "letter", strlen(keys), sent);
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
            if (it && g_last_input[0]) {
                /* 引擎 PendingInput 是权威输入串：即使事件带旧前缀/去重后与 sent
                 * 只有后缀关系，也把 sent 同步到真实输入，保证 cover 换算正确。 */
                resync_sent(sent, &sent_n, &sent_known, g_last_input, t9_mode);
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
        if (!strncmp(line, "DP ", 3)) {   /* 26 键双拼方案：0 全拼 / 1 搜狗 / 2 微软 / 3 小鹤 / 4 加加 / 5 自然码 / 6 紫光 / 7 智能 ABC */
            int solution = atoi(line + 3);
            if (solution < 0 || solution > 7) solution = 0;
            g_double_pin_solution = solution;
            apply_double_pin_config();
            fprintf(stderr, "[daemon] double_pin_solution=%d\n", g_double_pin_solution);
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

