#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <jni.h>
#include <cstdio>
#include <string>
#include <vector>
#include <fstream>
#include <sched.h>
#include <android/log.h>

#include "tinyasr.h"
#include "tinylid.h"

#define LOG_TAG "TinyAsrJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

class JString {
public:
    JString(JNIEnv *env, jstring value) : env_(env), value_(value), chars_(nullptr) {
        if (value_ != nullptr) {
            chars_ = env_->GetStringUTFChars(value_, nullptr);
        }
    }

    ~JString() {
        if (value_ != nullptr && chars_ != nullptr) {
            env_->ReleaseStringUTFChars(value_, chars_);
        }
    }

    const char *c_str() const { return chars_ != nullptr ? chars_ : ""; }

private:
    JNIEnv *env_;
    jstring value_;
    const char *chars_;
};

class JFloatArray {
public:
    JFloatArray(JNIEnv *env, jfloatArray value) : env_(env), value_(value), data_(nullptr) {
        if (value_ != nullptr) {
            data_ = env_->GetFloatArrayElements(value_, nullptr);
        }
    }

    ~JFloatArray() {
        if (value_ != nullptr && data_ != nullptr) {
            env_->ReleaseFloatArrayElements(value_, data_, JNI_ABORT);
        }
    }

    const float *data() const { return data_; }
    jsize size() const { return data_ != nullptr ? env_->GetArrayLength(value_) : 0; }

private:
    JNIEnv *env_;
    jfloatArray value_;
    jfloat *data_;
};

int pin_to_big_cores() {
    int cap[CPU_SETSIZE];
    int n = 0;
    int max = 0;
    int big = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[64];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == nullptr) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max) max = cap[n];
    }
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) {
        if (max > 0 && cap[i] * 10 >= max * 9) {
            CPU_SET(i, &set);
            big++;
        }
    }
    if (big > 0) sched_setaffinity(0, sizeof set, &set);
    return big;
}

bool read_file(const char *path, std::vector<uint8_t> &out) {
    std::ifstream file(path, std::ios::binary | std::ios::ate);
    if (!file) return false;
    std::streamsize size = file.tellg();
    if (size <= 0) return false;
    file.seekg(0, std::ios::beg);
    out.resize(static_cast<size_t>(size));
    return static_cast<bool>(file.read(reinterpret_cast<char *>(out.data()), size));
}

void throw_runtime(JNIEnv *env, const std::string &message) {
    jclass cls = env->FindClass("java/lang/RuntimeException");
    if (cls != nullptr) {
        env->ThrowNew(cls, message.c_str());
    }
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_diego_awedio_tinyasr_TinyAsrLib_version(JNIEnv *env, jobject thiz) {
    return static_cast<jint>(tinyasr_version());
}

JNIEXPORT jbyteArray JNICALL
Java_com_diego_awedio_tinyasr_TinyAsrLib_transcribeFile(
        JNIEnv *env,
        jobject thiz,
        jstring model_path_str,
        jstring vad_path_str,
        jstring para_path_str,
        jstring language_str,
        jfloatArray samples_array) {
    if (model_path_str == nullptr || vad_path_str == nullptr || language_str == nullptr) {
        throw_runtime(env, "Missing required argument");
        return nullptr;
    }
    if (samples_array == nullptr) {
        throw_runtime(env, "Missing audio samples");
        return nullptr;
    }

    JString modelPath(env, model_path_str);
    JString vadPath(env, vad_path_str);
    JString paraPath(env, para_path_str);
    JString language(env, language_str);
    JFloatArray samples(env, samples_array);

    if (samples.data() == nullptr || samples.size() == 0) {
        throw_runtime(env, "Audio sample buffer is empty");
        return nullptr;
    }

    char err[512];
    err[0] = '\0';
    int bigCores = pin_to_big_cores();

    tinyasr_models *models = tinyasr_load_file(modelPath.c_str(), vadPath.c_str(), err, sizeof err);
    if (models == nullptr) {
        std::string message = "tinyasr_load_file failed: ";
        message += err;
        LOGE("%s", message.c_str());
        throw_runtime(env, message);
        return nullptr;
    }

    const char *para = paraPath.c_str();
    if (para[0] != '\0') {
        err[0] = '\0';
        if (tinyasr_set_para_file(models, para, err, sizeof err) != 1) {
            LOGI("tinyasr_set_para_file failed (continuing without paragraphing): %s", err);
        }
    }
    tinyasr_set_threads(models, static_cast<uint32_t>(bigCores > 0 ? bigCores : 1));

    err[0] = '\0';
    tinyasr_file *file = tinyasr_file_new(models, language.c_str(), 0, err, sizeof err);
    if (file == nullptr) {
        std::string message = "tinyasr_file_new failed: ";
        message += err;
        LOGE("%s", message.c_str());
        tinyasr_free(models);
        throw_runtime(env, message);
        return nullptr;
    }

    LOGI("Transcribing %d samples with tinyasr (model=%s, lang=%s, threads=%d)",
         samples.size(), modelPath.c_str(), language.c_str(), bigCores > 0 ? bigCores : 1);

    std::string chunks;
    const char *next = nullptr;
    const size_t totalSamples = static_cast<size_t>(samples.size());
    const size_t chunkSamples = 16000 * 10;
    size_t offset = 0;
    while (offset < totalSamples) {
        size_t count = totalSamples - offset;
        if (count > chunkSamples) count = chunkSamples;
        tinyasr_file_push(file, samples.data() + offset, count);
        offset += count;
        while ((next = tinyasr_file_next(file)) != nullptr) {
            chunks += next;
            chunks += '\n';
        }
    }
    tinyasr_file_finish(file);
    while ((next = tinyasr_file_next(file)) != nullptr) {
        chunks += next;
        chunks += '\n';
    }

    tinyasr_file_free(file);
    tinyasr_free(models);

    jbyteArray result = env->NewByteArray(static_cast<jsize>(chunks.size()));
    if (result == nullptr) return nullptr;
    env->SetByteArrayRegion(
            result,
            0,
            static_cast<jsize>(chunks.size()),
            reinterpret_cast<const jbyte *>(chunks.data()));
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_diego_awedio_tinyasr_TinyAsrLib_detectLanguage(
        JNIEnv *env,
        jobject thiz,
        jstring lid_path_str,
        jstring vad_path_str,
        jstring candidates_str,
        jfloatArray samples_array) {
    if (lid_path_str == nullptr || vad_path_str == nullptr || candidates_str == nullptr || samples_array == nullptr) {
        return nullptr;
    }

    JString lidPath(env, lid_path_str);
    JString vadPath(env, vad_path_str);
    JString candidates(env, candidates_str);
    JFloatArray samples(env, samples_array);
    if (samples.data() == nullptr || samples.size() == 0) {
        return nullptr;
    }

    std::vector<uint8_t> lidBytes;
    std::vector<uint8_t> vadBytes;
    if (!read_file(lidPath.c_str(), lidBytes) || !read_file(vadPath.c_str(), vadBytes)) {
        LOGE("Could not read tinylid or silero vad model files");
        return nullptr;
    }

    TinylidModel *lid = tinylid_load(lidBytes.data(), lidBytes.size());
    if (lid == nullptr) {
        LOGE("tinylid_load failed");
        return nullptr;
    }

    int bigCores = pin_to_big_cores();
    tinylid_set_threads(lid, static_cast<uint32_t>(bigCores > 0 ? bigCores : 1));
    if (tinylid_set_vad(lid, vadBytes.data(), vadBytes.size()) != 0) {
        LOGI("tinylid_set_vad failed; detecting from raw audio");
    }

    char lang[32];
    float probability = 0.0f;
    int32_t detected = tinylid_detect(
            lid,
            samples.data(),
            static_cast<size_t>(samples.size()),
            candidates.c_str(),
            lang,
            sizeof lang,
            &probability);
    tinylid_free(lid);

    if (detected != 1) {
        return nullptr;
    }

    char result[64];
    snprintf(result, sizeof result, "%s|%f", lang, static_cast<double>(probability));
    return env->NewStringUTF(result);
}

}
