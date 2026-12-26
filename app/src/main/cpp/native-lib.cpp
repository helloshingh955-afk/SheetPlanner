#include <jni.h>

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

extern "C" JNIEXPORT jint JNICALL
Java_com_abhishek_sheetplanner_NativeEngine_findRowForY(
        JNIEnv* env, jobject, jfloatArray prefixSums, jint rowCount, jfloat y) {
    if (!prefixSums || rowCount <= 0) return 0;
    jsize len = env->GetArrayLength(prefixSums);
    if (len < rowCount + 1) return 0;

    jfloat* arr = env->GetFloatArrayElements(prefixSums, nullptr);
    if (!arr) return 0;

    jint result = 0;
    if (y <= arr[0]) {
        result = 0;
    } else if (y >= arr[rowCount]) {
        result = rowCount - 1;
    } else {
        jint lo = 0;
        jint hi = rowCount - 1;
        while (lo <= hi) {
            jint mid = lo + ((hi - lo) >> 1);
            if (arr[mid] <= y && y < arr[mid + 1]) {
                result = mid;
                break;
            } else if (y < arr[mid]) {
                hi = mid - 1;
            } else {
                lo = mid + 1;
            }
        }
        if (result < 0) result = 0;
        if (result >= rowCount) result = rowCount - 1;
    }

    env->ReleaseFloatArrayElements(prefixSums, arr, JNI_ABORT);
    return result;
}
