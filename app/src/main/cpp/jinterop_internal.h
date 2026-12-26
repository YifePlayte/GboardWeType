#ifndef WETYPE_JINTEROP_INTERNAL_H
#define WETYPE_JINTEROP_INTERNAL_H

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <dirent.h>
#include <sys/stat.h>
#include <sys/socket.h>
#include <dlfcn.h>
#include <link.h>
#include <poll.h>
#include <stdint.h>
#include <stddef.h>
#include <stdarg.h>
#include <pthread.h>
#include <errno.h>
#include "jni.h"
#include "fake_jni_types.h"
#include "candidate_queue.h"
#include "line_protocol.h"
#include "candidate_cache.h"

#define ENV_SLOTS 300
#define CLOUD_QUEUE 8

typedef enum { R_JOBJ, R_JARR, R_JBYTES } RKind;
typedef struct { void *p; RKind k; long t; int pin; } REnt;
typedef struct { long it, sid; int type; int version; char input[128]; } CloudEvent;

extern int g_verbose;
#define LOG(...) do { if (g_verbose) { printf("[env] " __VA_ARGS__); fflush(stdout);} } while (0)

extern void capture_syllables(long, void *);
extern const char *cls_name(void *);
extern void copy_last_input(char *, size_t);
extern long f2bits(float);
extern long g_active_sid;
extern __thread long g_callback_sid;
extern pthread_mutex_t g_cand_mu;
extern JObj *g_cloud_obj;
extern CloudEvent g_cloud_q[8];
extern int g_cloud_qn;
extern char *g_clsreg[2048];
extern int g_clsrn;
extern int g_daemon_mode;
extern void *g_env;
extern JBytes *g_last_bytes;
extern __thread JObj *g_local_obj;
extern __thread char g_pend_input[256];
extern __thread char g_pend_internal[512];
extern __thread long g_pend_it;
extern __thread int g_pend_known;
extern __thread char g_pi_acc[512];
extern __thread char g_pi_cov[512];
extern __thread int g_pi_have;
extern __thread char g_pi_last[256];
extern __thread char g_pi_vis[512];
extern void gwt_cloud_event(void);
extern int gwt_embedded;
extern int is_jobj(const void *);
extern JField *obj_get(JObj *, const char *);
extern JObj *obj_new(const char *);
extern void obj_set(JObj *, const char *, char, const void *);
extern void obj_setf(JObj *, const char *, char, const void *, char);
extern long probe_listener(long, long, long, long);
extern void reg_add(void *, RKind);
extern void reg_pin(void *, int);
extern void release_event(long);
extern JObj *str_obj(const char *);
extern void *stub_default(void);
extern JObj g_expt_map, g_expt_keys, g_expt_entries, g_expt_iter, g_expt_entry;
extern JArr g_expt_key_array, g_expt_entry_array;
extern void build_env(void);
extern void build_vm(void);
extern void *vmptr;
typedef long (*onload_fn)(void *vm, void *reserved);
extern long g_last_iterator;
extern void dump_obj(JObj *o);
extern long F_GetArrayLength(void *env, void *arr);
extern void *F_GetObjectArrayElement(void *env, void *arr, long idx);
extern void cos_start(void *h, void *env);
extern void cos_job_complete(int job, int code);

/* daemon protocol shared symbols */
extern int g_association;
extern int g_emoji;
extern int g_gc_debug;
extern long g_group_fs;
extern long g_group_hv;
extern int g_kaomoji;
extern int g_smart_spelling;
extern int g_spelling_correct;
extern int g_tac_reason;
extern void apply_aux_config(void);
extern void apply_double_pin_config(void);
extern int g_double_pin_solution;
extern void apply_group_sync_config(void);
extern void apply_plus_config(void);
extern void apply_session_host_flags(void);
extern void blacklist_add_display(int);
extern void cid_copies_clear(void);
extern void clear_syllables(void);
extern int cmd_next_is_batch(void);
extern int cmd_read(char *, size_t, int);
extern int daemon_append_cloud_cands(void *, void *);
extern int daemon_append_cloud_input(void *, void *, const char *);
extern void daemon_apply_context(void *, long);
extern int daemon_batch_size(int);
extern void daemon_call_select(void *, long, int);
extern void daemon_drop_cloud_events(void *);
extern void daemon_drop_events(void *);
extern int daemon_fetch_cands(void *, void *, long, size_t, int);
extern int daemon_fetch_cands_local(void *, void *, long, size_t, int);
extern int daemon_fetch_more(void *, void *, size_t, int);
extern void daemon_key(void *, long, char, const char *);
extern long daemon_new_session(void *);
extern void daemon_reply_cands(int, int);
extern void daemon_reset_input_caches(void);
extern long daemon_take_queued(const char *, int, void *);
extern long daemon_wait_queued(const char *, int, int, void *);
extern long daemon_wait_cand(const char *, int, void *, int *);
extern long daemon_wait_first(int, void *, int *);
extern char g_app_name[256];
extern unsigned long g_cand_callback_count;
extern int g_ccover[10000];
extern JBytes *g_cid[10000];
extern char g_cpinyin[10000][256];
extern char g_ct[10000][256];
extern int g_ct_n;
extern long g_cur_it;
extern int g_english_autocorrect;
extern uint32_t g_fuzzy_flags;
extern long g_gc_grace_ms;
extern int g_gc_off;
extern long g_group_id;
extern JObj g_group_info;
extern int g_group_seen;
extern int g_host_alt_kb;
extern int g_host_custom_emoji;
extern int g_host_custom_phrase;
extern int g_host_hardware_kb;
extern int g_host_large_screen;
extern int g_host_request_ai;
extern int g_input_type;
extern int g_keyboard_type;
extern char g_last_input[128];
extern void *g_native_dci;
extern uint32_t g_native_version;
extern int g_numeric_keyboard;
extern char g_place_holder[256];
extern int g_plus_mode;
extern size_t g_reg_keep_from;
extern pthread_mutex_t g_reg_mu;
extern size_t g_regn;
extern JObj g_sesscfg;
extern char g_syll_ids[32][160];
extern pthread_mutex_t g_syll_mu;
extern int g_syll_n;
extern char g_syll_opts[32][64];
extern void *g_sym_syl;
extern const char *g_t9_pattern;
extern JObj g_tac;
extern int g_tac_valid;
extern int harness_net_login(void *, const char *);
extern char *hex_dup(const char *);
extern char *hex_to_alloc(const char *);
extern int hexv(char);
extern int is_special_keyboard_input(void);
extern long mono_ms(void);
extern void proto_printf(const char *, ...);
extern void reg_sweep(void);
extern void resync_sent(char *, size_t *, int *, const char *, int);
extern const char *t9_group(int);
extern void run_daemon(void *h, long sid);
/* daemon candidates / shared helpers */
extern int gwt_has_glyph(const char *text);
extern int reg_release(void *);
extern long long obj_long_field(JObj *, const char *, long long);
extern int obj_int_field(JObj *, const char *, int);
extern void set_last_input(const char *);
extern int t9_pattern_matches(const char *, const char *);
extern int t9_input_matches(const char *);
extern char t9_digit_for(char);
extern const char *cand_text(JObj *);
extern void cand_pinyin(JObj *, char *, size_t);
extern void word_syllables(const char *, char *, size_t);
extern char g_pending_input[512];
extern char g_fetch_internal[512];
extern int g_proto_fd;
extern pthread_cond_t g_cand_cv;
extern CandEvent g_cand_q[CAND_QUEUE];
extern int g_cand_qn;
extern CandCache g_local_cache;

#endif /* WETYPE_JINTEROP_INTERNAL_H */
