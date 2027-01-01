/* JNI bridge for tinyasr (https://github.com/dkaraush/tinyasr, Apache-2.0, vendored in this directory).
 * One recognizer model per call; audio is 16 kHz mono short PCM from HexVoiceInput. The result is a
 * UTF-8 JSON array of tinyasr's word events ({"text": ...}) for TinyAsrEngine to join. */
#include <jni.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>
#include "tinyasr.h"
#include "tinylid.h"

#define TAG "TinyAsrJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define PUSH_CHUNK 16000
/* Enough for "implement" to win over its Armenian spelling; plain Armenian stays as it was. */
#define PHRASE_SCORE 1.0f
#define ABORT_RING_SIZE 16

/* Recently aborted decode job ids (unique monotonic ids from Java); lock-free so abort() can be
 * called from any thread while decode() holds the engine lock. */
static _Atomic jlong g_aborted_jobs[ABORT_RING_SIZE];
static _Atomic uint32_t g_abort_cursor;

static int job_is_aborted(jlong job)
{
  if (job == 0)
    return 0;
  for (int i = 0; i < ABORT_RING_SIZE; i++)
    if (atomic_load_explicit(&g_aborted_jobs[i], memory_order_acquire) == job)
      return 1;
  return 0;
}

JNIEXPORT void JNICALL
Java_juloo_keyboard2_voice_TinyAsrNative_abort(JNIEnv *env, jclass cls, jlong job)
{
  (void)env;
  (void)cls;
  if (job == 0)
    return;
  uint32_t slot = atomic_fetch_add_explicit(&g_abort_cursor, 1, memory_order_relaxed)
      % ABORT_RING_SIZE;
  atomic_store_explicit(&g_aborted_jobs[slot], job, memory_order_release);
}

JNIEXPORT jlong JNICALL
Java_juloo_keyboard2_voice_TinyAsrNative_load(JNIEnv *env, jclass cls,
    jstring asr_path, jstring vad_path)
{
  const char *asr = (*env)->GetStringUTFChars(env, asr_path, NULL);
  const char *vad = (*env)->GetStringUTFChars(env, vad_path, NULL);
  char err[512] = {0};
  tinyasr_models *m = NULL;
  if (asr != NULL && vad != NULL)
    m = tinyasr_load_file(asr, vad, err, sizeof err);
  if (m == NULL)
    LOGE("load failed: %s", err);
  if (asr != NULL)
    (*env)->ReleaseStringUTFChars(env, asr_path, asr);
  if (vad != NULL)
    (*env)->ReleaseStringUTFChars(env, vad_path, vad);
  return (jlong)(intptr_t)m;
}

JNIEXPORT void JNICALL
Java_juloo_keyboard2_voice_TinyAsrNative_free(JNIEnv *env, jclass cls, jlong handle)
{
  tinyasr_free((tinyasr_models *)(intptr_t)handle);
}

typedef struct
{
  char *data;
  size_t len;
  size_t cap;
  int first;
  int failed;
} buffer;

static void buffer_append(buffer *b, const char *s, size_t n)
{
  if (b->failed)
    return;
  if (b->len + n + 1 > b->cap)
  {
    size_t cap = b->cap < 4096 ? 4096 : b->cap;
    while (cap < b->len + n + 1)
      cap *= 2;
    char *p = realloc(b->data, cap);
    if (p == NULL)
    {
      b->failed = 1;
      return;
    }
    b->data = p;
    b->cap = cap;
  }
  memcpy(b->data + b->len, s, n);
  b->len += n;
  b->data[b->len] = '\0';
}

/* Appends the elements of a JSON array, dropping its brackets. */
static void append_array(buffer *b, const char *json)
{
  if (json == NULL)
    return;
  while (*json == ' ' || *json == '\n' || *json == '\t')
    json++;
  size_t n = strlen(json);
  if (n < 2 || json[0] != '[' || json[n - 1] != ']')
    return;
  const char *inner = json + 1;
  size_t inner_len = n - 2;
  while (inner_len > 0 && (inner[inner_len - 1] == ' ' || inner[inner_len - 1] == '\n'))
    inner_len--;
  while (inner_len > 0 && (*inner == ' ' || *inner == '\n'))
  {
    inner++;
    inner_len--;
  }
  if (inner_len == 0)
    return;
  if (!b->first)
    buffer_append(b, ",", 1);
  b->first = 0;
  buffer_append(b, inner, inner_len);
}

static void drain(tinyasr_file *f, buffer *b)
{
  const char *j;
  while ((j = tinyasr_file_next(f)) != NULL)
    append_array(b, j);
}

JNIEXPORT jbyteArray JNICALL
Java_juloo_keyboard2_voice_TinyAsrNative_decode(JNIEnv *env, jclass cls,
    jlong handle, jshortArray pcm, jint count, jstring language, jstring phrases, jlong job)
{
  tinyasr_models *m = (tinyasr_models *)(intptr_t)handle;
  if (m == NULL || pcm == NULL || count < 1 || job_is_aborted(job))
    return NULL;
  jsize avail = (*env)->GetArrayLength(env, pcm);
  if (count > avail)
    count = avail;
  const char *lang = (*env)->GetStringUTFChars(env, language, NULL);
  if (lang == NULL)
    return NULL;
  char err[512] = {0};
  tinyasr_file *f = tinyasr_file_new(m, lang, 4, err, sizeof err);
  (*env)->ReleaseStringUTFChars(env, language, lang);
  if (f == NULL)
  {
    LOGE("file_new failed: %s", err);
    return NULL;
  }
  if (phrases != NULL)
  {
    const char *list = (*env)->GetStringUTFChars(env, phrases, NULL);
    if (list == NULL)
    {
      tinyasr_file_free(f);
      return NULL;
    }
    tinyasr_file_set_phrases(f, list, PHRASE_SCORE);
    (*env)->ReleaseStringUTFChars(env, phrases, list);
  }
  jshort *shorts = malloc((size_t)count * sizeof(jshort));
  float *floats = malloc((size_t)count * sizeof(float));
  if (shorts == NULL || floats == NULL)
  {
    free(shorts);
    free(floats);
    tinyasr_file_free(f);
    return NULL;
  }
  (*env)->GetShortArrayRegion(env, pcm, 0, count, shorts);
  if ((*env)->ExceptionCheck(env))
  {
    free(shorts);
    free(floats);
    tinyasr_file_free(f);
    return NULL;
  }
  for (int i = 0; i < count; i++)
    floats[i] = (float)shorts[i] / 32768.0f;
  free(shorts);

  int aborted = 0;
  buffer b = {0};
  b.first = 1;
  buffer_append(&b, "[", 1);
  for (int off = 0; off < count; off += PUSH_CHUNK)
  {
    if (job_is_aborted(job))
    {
      aborted = 1;
      break;
    }
    int n = count - off < PUSH_CHUNK ? count - off : PUSH_CHUNK;
    tinyasr_file_push(f, floats + off, (size_t)n);
    drain(f, &b);
  }
  if (!aborted && job_is_aborted(job))
    aborted = 1;
  if (!aborted)
  {
    tinyasr_file_finish(f);
    drain(f, &b);
    buffer_append(&b, "]", 1);
  }
  free(floats);
  tinyasr_file_free(f);
  if (aborted)
  {
    free(b.data);
    return NULL;
  }

  jbyteArray result = NULL;
  if (!b.failed && b.data != NULL)
  {
    result = (*env)->NewByteArray(env, (jsize)b.len);
    if (result != NULL)
      (*env)->SetByteArrayRegion(env, result, 0, (jsize)b.len, (const jbyte *)b.data);
  }
  free(b.data);
  return result;
}

static jbyteArray json_bytes(JNIEnv *env, const char *json)
{
  if (json == NULL)
    return NULL;
  size_t len = strlen(json);
  jbyteArray result = (*env)->NewByteArray(env, (jsize)len);
  if (result != NULL)
    (*env)->SetByteArrayRegion(env, result, 0, (jsize)len, (const jbyte *)json);
  return result;
}

/* Converts count shorts starting at offset to floats; returns NULL on allocation/JNI error. */
static float *shorts_to_floats(JNIEnv *env, jshortArray pcm, jint offset, jint count)
{
  if (pcm == NULL || count < 1 || offset < 0)
    return NULL;
  jsize avail = (*env)->GetArrayLength(env, pcm);
  if (offset > avail || count > avail - offset)
    return NULL;
  jshort *shorts = malloc((size_t)count * sizeof(jshort));
  float *floats = malloc((size_t)count * sizeof(float));
  if (shorts == NULL || floats == NULL)
  {
    free(shorts);
    free(floats);
    return NULL;
  }
  (*env)->GetShortArrayRegion(env, pcm, offset, count, shorts);
  if ((*env)->ExceptionCheck(env))
  {
    free(shorts);
    free(floats);
    return NULL;
  }
  for (int i = 0; i < count; i++)
    floats[i] = (float)shorts[i] / 32768.0f;
  free(shorts);
  return floats;
}

JNIEXPORT jlong JNICALL
Java_juloo_keyboard2_voice_TinyAsrNative_sessionNew(JNIEnv *env, jclass cls,
    jlong handle, jstring language)
{
  tinyasr_models *m = (tinyasr_models *)(intptr_t)handle;
  if (m == NULL || language == NULL)
    return 0;
  const char *lang = (*env)->GetStringUTFChars(env, language, NULL);
  if (lang == NULL)
    return 0;
  char err[512] = {0};
  tinyasr_session *s = tinyasr_session_new(m, lang, NULL, 4, 0, err, sizeof err);
  if (s == NULL)
    LOGE("session_new failed: %s", err);
  (*env)->ReleaseStringUTFChars(env, language, lang);
  return (jlong)(intptr_t)s;
}

JNIEXPORT jbyteArray JNICALL
Java_juloo_keyboard2_voice_TinyAsrNative_sessionPush(JNIEnv *env, jclass cls,
    jlong handle, jshortArray pcm, jint offset, jint count)
{
  tinyasr_session *s = (tinyasr_session *)(intptr_t)handle;
  if (s == NULL)
    return NULL;
  float *floats = shorts_to_floats(env, pcm, offset, count);
  if (floats == NULL)
    return NULL;
  const char *json = tinyasr_session_push(s, floats, (size_t)count);
  jbyteArray result = json_bytes(env, json);
  free(floats);
  return result;
}

JNIEXPORT jbyteArray JNICALL
Java_juloo_keyboard2_voice_TinyAsrNative_sessionFinish(JNIEnv *env, jclass cls, jlong handle)
{
  tinyasr_session *s = (tinyasr_session *)(intptr_t)handle;
  if (s == NULL)
    return NULL;
  return json_bytes(env, tinyasr_session_finish(s));
}

JNIEXPORT void JNICALL
Java_juloo_keyboard2_voice_TinyAsrNative_sessionFree(JNIEnv *env, jclass cls, jlong handle)
{
  tinyasr_session_free((tinyasr_session *)(intptr_t)handle);
}

static uint8_t *read_file(const char *path, size_t *len_out)
{
  FILE *f = fopen(path, "rb");
  if (f == NULL)
    return NULL;
  if (fseek(f, 0, SEEK_END) != 0)
  {
    fclose(f);
    return NULL;
  }
  long len = ftell(f);
  if (len < 0)
  {
    fclose(f);
    return NULL;
  }
  rewind(f);
  uint8_t *data = malloc((size_t)len);
  if (data == NULL)
  {
    fclose(f);
    return NULL;
  }
  if (fread(data, 1, (size_t)len, f) != (size_t)len)
  {
    fclose(f);
    free(data);
    return NULL;
  }
  fclose(f);
  *len_out = (size_t)len;
  return data;
}

JNIEXPORT jlong JNICALL
Java_juloo_keyboard2_voice_TinyAsrNative_lidLoad(JNIEnv *env, jclass cls,
    jstring lid_path, jstring vad_path)
{
  const char *lp = (*env)->GetStringUTFChars(env, lid_path, NULL);
  const char *vp = (*env)->GetStringUTFChars(env, vad_path, NULL);
  TinylidModel *m = NULL;
  if (lp != NULL)
  {
    size_t len = 0;
    uint8_t *bytes = read_file(lp, &len);
    if (bytes != NULL)
    {
      m = tinylid_load(bytes, len);
      free(bytes);
    }
  }
  if (m != NULL && vp != NULL)
  {
    size_t vlen = 0;
    uint8_t *vbytes = read_file(vp, &vlen);
    if (vbytes != NULL)
    {
      if (tinylid_set_vad(m, vbytes, vlen) != 0)
        LOGE("tinylid_set_vad failed");
      free(vbytes);
    }
    else
    {
      LOGE("cannot read VAD file");
    }
  }
  if (m == NULL)
    LOGE("tinylid_load failed");
  if (lp != NULL)
    (*env)->ReleaseStringUTFChars(env, lid_path, lp);
  if (vp != NULL)
    (*env)->ReleaseStringUTFChars(env, vad_path, vp);
  return (jlong)(intptr_t)m;
}

JNIEXPORT void JNICALL
Java_juloo_keyboard2_voice_TinyAsrNative_lidFree(JNIEnv *env, jclass cls, jlong handle)
{
  tinylid_free((TinylidModel *)(intptr_t)handle);
}

JNIEXPORT jstring JNICALL
Java_juloo_keyboard2_voice_TinyAsrNative_lidDetect(JNIEnv *env, jclass cls,
    jlong handle, jshortArray pcm, jint count, jstring candidates)
{
  TinylidModel *m = (TinylidModel *)(intptr_t)handle;
  if (m == NULL || pcm == NULL || count < 1 || candidates == NULL)
    return NULL;
  jsize avail = (*env)->GetArrayLength(env, pcm);
  if (count > avail)
    count = avail;
  const char *cand = (*env)->GetStringUTFChars(env, candidates, NULL);
  if (cand == NULL)
    return NULL;
  jshort *shorts = malloc((size_t)count * sizeof(jshort));
  float *floats = malloc((size_t)count * sizeof(float));
  jstring result = NULL;
  if (shorts == NULL || floats == NULL)
    goto done;
  (*env)->GetShortArrayRegion(env, pcm, 0, count, shorts);
  if ((*env)->ExceptionCheck(env))
    goto done;
  for (int i = 0; i < count; i++)
    floats[i] = (float)shorts[i] / 32768.0f;
  char out[64] = {0};
  float p = 0;
  int32_t r = tinylid_detect(m, floats, (size_t)count, cand, out, sizeof out, &p);
  if (r != 1)
  {
    /* r == 0 (no speech / no matching candidate) is normal while gating live audio. */
    if (r != 0)
      LOGE("tinylid_detect returned %d", r);
    goto done;
  }
  LOGI("tinylid_detect language=%s p=%.3f", out, p);
  {
    char joined[96];
    snprintf(joined, sizeof joined, "%s|%.4f", out, (double)p);
    result = (*env)->NewStringUTF(env, joined);
  }
done:
  free(shorts);
  free(floats);
  (*env)->ReleaseStringUTFChars(env, candidates, cand);
  return result;
}

JNIEXPORT jfloat JNICALL
Java_juloo_keyboard2_voice_TinyAsrNative_takeFit(JNIEnv *env, jclass cls)
{
  (void)env;
  (void)cls;
  return tinyasr_take_fit();
}

#define MAX_CANDIDATES 16

JNIEXPORT jfloatArray JNICALL
Java_juloo_keyboard2_voice_TinyAsrNative_lidProbabilities(JNIEnv *env, jclass cls,
    jlong handle, jshortArray pcm, jint offset, jint count, jstring candidates)
{
  (void)cls;
  TinylidModel *m = (TinylidModel *)(intptr_t)handle;
  if (m == NULL || pcm == NULL || candidates == NULL || offset < 0 || count < 1
      || offset > (*env)->GetArrayLength(env, pcm) - count)
    return NULL;
  char codes[128];
  const char *listed = (*env)->GetStringUTFChars(env, candidates, NULL);
  if (listed == NULL)
    return NULL;
  int length = snprintf(codes, sizeof codes, "%s", listed);
  (*env)->ReleaseStringUTFChars(env, candidates, listed);
  if (length < 0 || (size_t)length >= sizeof codes)
    return NULL;
  uint32_t known = tinylid_num_languages(m);
  jshort *shorts = malloc((size_t)count * sizeof(jshort));
  float *floats = malloc((size_t)count * sizeof(float));
  float *speech = malloc((size_t)count * sizeof(float));
  float *probs = calloc(known, sizeof(float));
  jfloatArray result = NULL;
  if (shorts == NULL || floats == NULL || speech == NULL || probs == NULL)
    goto done;
  (*env)->GetShortArrayRegion(env, pcm, offset, count, shorts);
  if ((*env)->ExceptionCheck(env))
    goto done;
  for (int i = 0; i < count; i++)
    floats[i] = (float)shorts[i] / 32768.0f;
  int64_t heard = tinylid_speech(m, floats, (size_t)count, speech);
  if (heard == 0)
    goto done;
  /* -1: no voice detector, so everything is taken as speech. */
  if (tinylid_predict(m, heard < 0 ? floats : speech, heard < 0 ? (size_t)count : (size_t)heard,
      16000, 0, probs) != 0 || tinylid_restrict(m, probs, codes, probs) != 0)
  {
    LOGE("tinylid_predict failed");
    goto done;
  }
  float found[MAX_CANDIDATES] = {0};
  jsize wanted = 0;
  char *rest = codes;
  for (char *code; wanted < MAX_CANDIDATES && (code = strtok_r(rest, ",", &rest)) != NULL; wanted++)
    for (uint32_t l = 0; l < known; l++)
      if (strcmp(tinylid_language(m, l), code) == 0)
        found[wanted] = probs[l];
  result = (*env)->NewFloatArray(env, wanted);
  if (result != NULL)
    (*env)->SetFloatArrayRegion(env, result, 0, wanted, found);
done:
  free(shorts);
  free(floats);
  free(speech);
  free(probs);
  return result;
}
