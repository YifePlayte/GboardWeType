#ifndef WETYPE_FAKE_JNI_TABLE_H
#define WETYPE_FAKE_JNI_TABLE_H

/* Fake JNIEnv function table and JNI entry points (included by jinterop.c
 * after its shared state declarations). */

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


#endif /* WETYPE_FAKE_JNI_TABLE_H */
