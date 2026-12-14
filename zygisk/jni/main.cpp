// AOSPIsland Zygisk module: injects the island into com.android.systemui without LSPosed.
// Built with the Android NDK; packaged as a Magisk module (module.prop + zygisk/<abi>.so).

#include <jni.h>
#include <android/log.h>
#include <unistd.h>
#include <cstring>
#include <thread>

#include "zygisk.hpp"

using zygisk::Api;
using zygisk::AppSpecializeArgs;
using zygisk::ModuleBase;

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "AOSPIslandZygisk", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "AOSPIslandZygisk", __VA_ARGS__)

static JavaVM *g_vm = nullptr;

static jobject current_application(JNIEnv *env) {
    jclass cls = env->FindClass("android/app/ActivityThread");
    if (cls == nullptr) { if (env->ExceptionCheck()) env->ExceptionClear(); return nullptr; }
    jmethodID m = env->GetStaticMethodID(cls, "currentApplication", "()Landroid/app/Application;");
    if (m == nullptr) { if (env->ExceptionCheck()) env->ExceptionClear(); env->DeleteLocalRef(cls); return nullptr; }
    jobject app = env->CallStaticObjectMethod(cls, m);
    env->DeleteLocalRef(cls);
    return app;
}

// Wait for the SystemUI Application, load the island APK's dex and call ZygiskBridge.enter(app).
static void inject_bridge(JNIEnv *env) {
    jobject app = nullptr;
    for (int i = 0; i < 150; i++) {
        app = current_application(env);
        if (app != nullptr) break;
        usleep(200 * 1000);
    }
    if (app == nullptr) { LOGE("no Application after 30s, giving up"); return; }

    jclass appCls = env->GetObjectClass(app);
    jmethodID getPm = env->GetMethodID(appCls, "getPackageManager", "()Landroid/content/pm/PackageManager;");
    jmethodID getPkg = env->GetMethodID(appCls, "getPackageName", "()Ljava/lang/String;");
    jmethodID getCl = env->GetMethodID(appCls, "getClassLoader", "()Ljava/lang/ClassLoader;");
    jobject pm = env->CallObjectMethod(app, getPm);
    jstring pkg = (jstring) env->CallObjectMethod(app, getPkg);
    jobject cl_parent = env->CallObjectMethod(app, getCl);
    if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); return; }

    jclass pmCls = env->GetObjectClass(pm);
    jmethodID getPi = env->GetMethodID(pmCls, "getPackageInfo", "(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;");
    jobject pi = env->CallObjectMethod(pm, getPi, pkg, 0);
    if (pi == nullptr) { LOGE("PackageInfo null"); return; }
    jclass piCls = env->GetObjectClass(pi);
    jobject ai = env->GetObjectField(pi, env->GetFieldID(piCls, "applicationInfo", "Landroid/content/pm/ApplicationInfo;"));
    jstring src = (jstring) env->GetObjectField(ai, env->GetFieldID(env->GetObjectClass(ai), "sourceDir", "Ljava/lang/String;"));
    if (src == nullptr) { LOGE("APK path null"); return; }

    jclass pclCls = env->FindClass("dalvik/system/PathClassLoader");
    jmethodID pclCtor = env->GetMethodID(pclCls, "<init>", "(Ljava/lang/String;Ljava/lang/ClassLoader;)V");
    jobject loader = env->NewObject(pclCls, pclCtor, src, cl_parent);
    jmethodID loadClass = env->GetMethodID(pclCls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    jclass bridge = (jclass) env->CallObjectMethod(loader, loadClass, env->NewStringUTF("com.faroquetech.aospisland.zyg.ZygiskBridge"));
    if (env->ExceptionCheck() || bridge == nullptr) {
        if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
        LOGE("ZygiskBridge class not found (is the AOSPIsland app installed?)");
        return;
    }
    jmethodID enter = env->GetStaticMethodID(bridge, "enter", "(Landroid/app/Application;)V");
    if (enter == nullptr) { LOGE("ZygiskBridge.enter not found"); return; }
    env->CallStaticVoidMethod(bridge, enter, app);
    if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); return; }
    LOGI("AOSPIsland bridge started from %s", env->GetStringUTFChars(src, nullptr));
}

class IslandModule : public ModuleBase {
public:
    void onLoad(Api *api, JNIEnv *env) override {
        this->api = api;
        this->env = env;
        env->GetJavaVM(&g_vm);
    }

    void preAppSpecialize(AppSpecializeArgs *args) override {
        const char *name = env->GetStringUTFChars(args->nice_name, nullptr);
        if (name != nullptr) {
            if (strcmp(name, "com.android.systemui") == 0) should_inject = true;
            env->ReleaseStringUTFChars(args->nice_name, name);
        }
    }

    void postAppSpecialize(const AppSpecializeArgs *) override {
        if (!should_inject) return;
        std::thread([] {
            JNIEnv *e = nullptr;
            if (g_vm == nullptr || g_vm->AttachCurrentThread(&e, nullptr) != JNI_OK) { LOGE("AttachCurrentThread failed"); return; }
            inject_bridge(e);
            g_vm->DetachCurrentThread();
        }).detach();
    }

private:
    Api *api = nullptr;
    JNIEnv *env = nullptr;
    bool should_inject = false;
};

REGISTER_ZYGISK_MODULE(IslandModule)
