#include <jni.h>
#include <string>
#include <algorithm>
#include <cctype>

extern "C" JNIEXPORT jfloat JNICALL
Java_com_abhishek_sheetplanner_NativeEngine_clampZoom(
        JNIEnv*, jobject, jfloat zoom) {
    if (zoom < 0.4f) return 0.4f;
    if (zoom > 3.0f) return 3.0f;
    return zoom;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_abhishek_sheetplanner_NativeEngine_clampIndex(
        JNIEnv*, jobject, jint val, jint minVal, jint maxVal) {
    if (val < minVal) return minVal;
    if (val > maxVal) return maxVal;
    return val;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_abhishek_sheetplanner_NativeEngine_containsIgnoreCase(
        JNIEnv* env, jobject, jstring haystack, jstring needle) {
    if (!haystack || !needle) return JNI_FALSE;
    const char* hC = env->GetStringUTFChars(haystack, nullptr);
    const char* nC = env->GetStringUTFChars(needle, nullptr);
    std::string h(hC ? hC : "");
    std::string n(nC ? nC : "");
    env->ReleaseStringUTFChars(haystack, hC);
    env->ReleaseStringUTFChars(needle, nC);
    if (n.empty()) return JNI_FALSE;

    auto toLow = [](std::string& s) {
        std::transform(s.begin(), s.end(), s.begin(),
                       [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
    };
    toLow(h);
    toLow(n);
    return (h.find(n) != std::string::npos) ? JNI_TRUE : JNI_FALSE;
}
