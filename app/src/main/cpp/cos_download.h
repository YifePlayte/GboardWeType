/* 官方 JNI COS 宿主桥。
 * - Android：预签名 URL 交给宿主（WeTypeCos）用 HTTPS PUT/GET 传输，完成后回调引擎。
 * - 桌面桥（WETYPE_COS_FD）：下载经 socketpair 交给外部进程；上传直接报失败。 */
#include <sys/socket.h>
#define COS_MAGIC 0x57434f31u
static int cos_fd=-1,cos_next=1;
static pthread_mutex_t cos_mu=PTHREAD_MUTEX_INITIALIZER;
static void (*cos_complete)(void *,void *,int,int);
static void *cos_env;
static int cos_io(void *buf,size_t len,int writing) {
    unsigned char *p=buf;
    while(len){ssize_t n=writing?send(cos_fd,p,len,MSG_NOSIGNAL):recv(cos_fd,p,len,0);
        if(n<0 && errno==EINTR)continue;if(n<=0)return -1;p+=n;len-=n;}
    return 0;
}
static void cos_job_complete(int job,int code) {
    if(cos_complete) cos_complete(cos_env,NULL,job,code);
}
static void *cos_reader(void *unused) {
    uint32_t r[3];
    while(!cos_io(r,sizeof r,0)) {
        if(r[0]!=COS_MAGIC)break;
        /* 与 Android 异步任务一致，避免在 onClientCosAPI 尚未返回时完成。 */
        usleep(100000);
        cos_complete(cos_env,NULL,(int)r[1],(int)r[2]);
        fprintf(stderr,"[cos] download complete code=%d\n",(int)r[2]);
    }
    return NULL;
}
static void *cos_reject_upload(void *job) {
    usleep(100000);cos_complete(cos_env,NULL,(int)(intptr_t)job,-1);
    fprintf(stderr,"[cos] upload blocked, failure delivered\n");return NULL;
}
/* 进程内传输钩子（同库的 jni_bridge.c 提供；弱符号，桌面构建下为 NULL）。 */
__attribute__((weak)) int gwt_cos_transfer(const char *,const char *,int,int);
/* 引擎通过 SetObjectField 写 jstring，字段值可能是 String 对象而非裸 C 串。 */
static const char *cos_field_str(JObj *o,const char *name) {
    JField *f=o?obj_get(o,name):NULL;
    if(!f || !f->val) return NULL;
    if(f->type=='s') return (const char *)f->val;
    if(f->type=='o' && is_jobj((void *)f->val)) {
        JField *sf=obj_get((JObj *)f->val,".str");
        if(sf && sf->type=='s') return (const char *)sf->val;
    }
    return NULL;
}
static int cos_try_local(JIDToken *id,JObj *param,int download,int job) {
    if(!gwt_cos_transfer) return 0;
    const char *url=cos_field_str(param,"url");
    const char *path=cos_field_str(param,"file_path");
    if(!url || !path) {
        static int warned;
        if(!warned) { warned=1; fprintf(stderr,"[cos] param missing url/path (url=%p path=%p)\n",(void *)url,(void *)path); }
        return 0;
    }
    if(gwt_cos_transfer(url,path,!download,job)) return 0;
    fprintf(stderr,"[cos] local %s job=%d\n",download?"download":"upload",job);
    return 1;
}
static void cos_job_complete(int job,int code);
static long cos_request(JIDToken *id,JObj *param,int download) {
    if(!id || strcmp(id->name,"onClientCosAPI"))return -1;
    if(cos_fd<0) {
        pthread_mutex_lock(&cos_mu);int job=cos_next>0 && cos_next<INT32_MAX?cos_next++:-1;pthread_mutex_unlock(&cos_mu);
        if(job<0) return -1;
        if(cos_try_local(id,param,download,job)) return job;
        return -1;
    }
    if(!download){
        pthread_mutex_lock(&cos_mu);int job=cos_next>0 && cos_next<INT32_MAX?cos_next++:-1;pthread_mutex_unlock(&cos_mu);
        if(job<0)return -1;
        pthread_t thread;if(pthread_create(&thread,NULL,cos_reject_upload,(void *)(intptr_t)job))return -1;
        pthread_detach(thread);return job;
    }
    const char *names[]={"bucket_name","file_path","key","url"},*values[4];
    uint32_t frame[6]={COS_MAGIC,0,0,0,0,0};
    for(int i=0;i<4;i++){
        JField *f=param?obj_get(param,names[i]):NULL;
        if(!f || f->type!='s' || !f->val)return -1;
        values[i]=f->val;size_t n=strlen(values[i]);if(!n || n>16384)return -1;frame[i+2]=(uint32_t)n;
    }
    pthread_mutex_lock(&cos_mu);
    if(cos_next<=0 || cos_next==INT32_MAX){pthread_mutex_unlock(&cos_mu);return -1;}
    int job=cos_next++;frame[1]=job;int err=cos_io(frame,sizeof frame,1);
    for(int i=0;i<4 && !err;i++)err=cos_io((void *)values[i],frame[i+2],1);
    pthread_mutex_unlock(&cos_mu);
    if(err)return -1;
    fprintf(stderr,"[cos] download accepted\n");return job;
}
static void cos_start(void *h,void *env) {
    void (*enable)(void *,void *,unsigned char)=dlsym(h,"_Z28enable_native_client_cos_apiP7_JNIEnvP7_jclassh");
    cos_complete=dlsym(h,"_Z23client_cos_job_completeP7_JNIEnvP7_jclassii");
    if(!enable || !cos_complete)return;
    cos_env=env;                       /* 完成回调永远可用（Android 进程内实现） */
    enable(env,NULL,1);
    const char *s=getenv("WETYPE_COS_FD");if(!s)return;   /* 桌面桥：外部进程传输 */
    char *end;long fd=strtol(s,&end,10);if(*end || fd<3 || fd>INT32_MAX)return;
    cos_fd=(int)fd;pthread_t thread;
    if(pthread_create(&thread,NULL,cos_reader,NULL)){cos_fd=-1;return;}
    pthread_detach(thread);
}
