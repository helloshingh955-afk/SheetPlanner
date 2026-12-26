#include <jni.h>
#include <string>
#include <algorithm>
#include <cctype>

extern "C" JNIEXPORT jfloat JNICALL
Java_com_abhishek_sheetplanner_NativeEngine_clampZoom(
        JNIEnv* /* env */,
        jobject /* thiz */,
        jfloat zoom) {
    if (zoom < 0.4f) return 0.4f;
    if (zoom > 3.0f) return 3.0f;
    return zoom;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_abhishek_sheetplanner_NativeEngine_containsIgnoreCase(
        JNIEnv* env,
        jobject /* thiz */,
        jstring haystack,
        jstring needle) {
    if (!haystack || !needle) return JNI_FALSE;
    const char* hChars = env->GetStringUTFChars(haystack, nullptr);
    const char* nChars = env->GetStringUTFChars(needle, nullptr);

    std::string h(hChars ? hChars : "");
    std::string n(nChars ? nChars : "");

    env->ReleaseStringUTFChars(haystack, hChars);
    env->ReleaseStringUTFChars(needle, nChars);

    if (n.empty()) return JNI_FALSE;

    std::transform(h.begin(), h.end(), h.begin(), [](unsigned char c){ return std::tolower(c); });
    std::transform(n.begin(), n.end(), n.begin(), [](unsigned char c){ return std::tolower(c); });

    return (h.find(n) != std::string::npos) ? JNI_TRUE : JNI_FALSE;
}
