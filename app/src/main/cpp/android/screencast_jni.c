/*
 * ScreenCast — pont JNI entre le cœur AirPlay d'UxPlay (uxplay/) et Kotlin (UxPlayEngine.kt).
 *
 * Le cœur négocie la connexion (pairing, FairPlay), déchiffre la recopie d'écran et le son,
 * puis nous remet :
 *  - la vidéo en H.264 / H.265 « Annex-B » (SPS/PPS déjà placés devant les images clés) ;
 *  - le son encore compressé (ct = 2 ALAC, 4 AAC-LC, 8 AAC-ELD pour la recopie).
 * Kotlin décode avec MediaCodec (MirrorRenderer, MirrorAudio).
 *
 * Licence : GPLv3 (comme UxPlay).
 */
#include <jni.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>

#include "../uxplay/raop.h"
#include "../uxplay/dnssd.h"
#include "../uxplay/stream.h"
#include "../uxplay/logger.h"
#include "mdnsd_android.h"

#define TAG "ScreenCastUxPlay"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static JavaVM *g_vm = NULL;
static jobject g_engine = NULL;           /* instance UxPlayEngine (référence globale) */
static pthread_key_t g_env_key;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

static raop_t *g_raop = NULL;
static volatile int g_stopping = 0;

/* État du lecteur pour les vidéos AirPlay, mis à jour par Kotlin (nativeSetPlaybackInfo). */
static pthread_mutex_t g_pb_lock = PTHREAD_MUTEX_INITIALIZER;
static double g_pb_duration = 0.0;
static double g_pb_position = -1.0;   /* -1 : pas encore disponible */
static float g_pb_rate = 0.0f;
static dnssd_t *g_dnssd = NULL;
static unsigned short g_port = 0;

static jmethodID m_services_changed, m_client, m_connection, m_conn_reset,
    m_video_config, m_video_data, m_video_reset, m_video_flush,
    m_audio_format, m_audio_data, m_audio_flush, m_volume,
    m_url_play, m_url_seek, m_url_rate, m_url_stop;

/* ------------------------------------------------------------------ threads natifs → JVM */

static void detach_thread(void *unused) {
    (void) unused;
    if (g_vm) (*g_vm)->DetachCurrentThread(g_vm);
}

static JNIEnv *get_env(void) {
    JNIEnv *env = NULL;
    if (!g_vm) return NULL;
    if ((*g_vm)->GetEnv(g_vm, (void **) &env, JNI_VERSION_1_6) == JNI_OK) return env;
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return NULL;
    pthread_setspecific(g_env_key, env);   /* le destructeur détache le thread à sa fin */
    return env;
}

static void check_exception(JNIEnv *env) {
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
}

static jbyteArray to_bytes(JNIEnv *env, const void *data, int len) {
    if (len < 0) len = 0;
    jbyteArray array = (*env)->NewByteArray(env, len);
    if (array && len) (*env)->SetByteArrayRegion(env, array, 0, len, (const jbyte *) data);
    return array;
}

static jstring to_string(JNIEnv *env, const char *s) {
    return s ? (*env)->NewStringUTF(env, s) : NULL;
}

#define WITH_ENGINE(env) JNIEnv *env = get_env(); if (!env || !g_engine) return

/* ------------------------------------------------------------------ callbacks du cœur */

static void cb_log(void *cls, int level, const char *msg) {
    (void) cls;
    int prio = level <= LOGGER_ERR ? ANDROID_LOG_ERROR : level == LOGGER_WARNING ? ANDROID_LOG_WARN
             : level <= LOGGER_INFO ? ANDROID_LOG_INFO : ANDROID_LOG_DEBUG;
    __android_log_write(prio, TAG, msg);
}

static void cb_services_changed(void) {
    WITH_ENGINE(env);
    (*env)->CallVoidMethod(env, g_engine, m_services_changed);
    check_exception(env);
}

static void cb_report_client(void *cls, char *deviceid, char *model, char *name, bool *admit) {
    (void) cls;
    *admit = true;
    WITH_ENGINE(env);
    jstring jid = to_string(env, deviceid), jmodel = to_string(env, model), jname = to_string(env, name);
    *admit = (*env)->CallBooleanMethod(env, g_engine, m_client, jid, jmodel, jname);
    check_exception(env);
    (*env)->DeleteLocalRef(env, jid);
    (*env)->DeleteLocalRef(env, jmodel);
    (*env)->DeleteLocalRef(env, jname);
}

static void cb_conn_init(void *cls) {
    (void) cls;
    WITH_ENGINE(env);
    (*env)->CallVoidMethod(env, g_engine, m_connection, JNI_TRUE);
    check_exception(env);
}

static void cb_conn_destroy(void *cls) {
    (void) cls;
    WITH_ENGINE(env);
    (*env)->CallVoidMethod(env, g_engine, m_connection, JNI_FALSE);
    check_exception(env);
}

static void cb_conn_reset(void *cls, int reason) {
    (void) cls;
    WITH_ENGINE(env);
    (*env)->CallVoidMethod(env, g_engine, m_conn_reset, (jint) reason);
    check_exception(env);
}

static void cb_conn_feedback(void *cls) { (void) cls; }

static int cb_video_set_codec_and_size(void *cls, video_codec_t codec, unsigned short width_source,
                                       unsigned short height_source, unsigned short x_offset,
                                       unsigned short y_offset, unsigned short width, unsigned short height) {
    (void) cls; (void) x_offset; (void) y_offset;
    JNIEnv *env = get_env();
    if (!env || !g_engine) return 0;
    (*env)->CallVoidMethod(env, g_engine, m_video_config, (jboolean) (codec == VIDEO_CODEC_H265),
                           (jint) width_source, (jint) height_source, (jint) width, (jint) height);
    check_exception(env);
    return 0;
}

static void cb_video_process(void *cls, raop_ntp_t *ntp, video_decode_struct *data) {
    (void) cls; (void) ntp;
    WITH_ENGINE(env);
    jbyteArray bytes = to_bytes(env, data->data, data->data_len);
    if (!bytes) { check_exception(env); return; }
    (*env)->CallVoidMethod(env, g_engine, m_video_data, bytes, (jboolean) data->is_h265,
                           (jlong) data->ntp_time_remote);
    check_exception(env);
    (*env)->DeleteLocalRef(env, bytes);
}

static void cb_video_reset(void *cls, reset_type_t type) {
    (void) cls;
    /* Même nettoyage que UxPlay pour les vidéos AirPlay (HLS). */
    if (g_raop && !g_stopping) {
        if (type == RESET_TYPE_NOHOLD) {
            raop_destroy_airplay_video(g_raop, -1);
        } else if (type == RESET_TYPE_HLS_SHUTDOWN) {
            raop_destroy_airplay_video(g_raop, -1);
            raop_remove_hls_connections(g_raop);
        }
    }
    WITH_ENGINE(env);
    (*env)->CallVoidMethod(env, g_engine, m_video_reset, (jint) type);
    check_exception(env);
}

static void cb_video_flush(void *cls) {
    (void) cls;
    WITH_ENGINE(env);
    (*env)->CallVoidMethod(env, g_engine, m_video_flush);
    check_exception(env);
}

static void cb_video_pause(void *cls) { (void) cls; }
static void cb_video_resume(void *cls) { (void) cls; }

static void cb_audio_get_format(void *cls, unsigned char *ct, unsigned short *spf, bool *usingScreen,
                                bool *isMedia, uint64_t *audioFormat) {
    (void) cls; (void) audioFormat;
    WITH_ENGINE(env);
    (*env)->CallVoidMethod(env, g_engine, m_audio_format, (jint) *ct, (jint) *spf,
                           (jboolean) *usingScreen, (jboolean) *isMedia);
    check_exception(env);
}

static void cb_audio_process(void *cls, raop_ntp_t *ntp, audio_decode_struct *data) {
    (void) cls; (void) ntp;
    WITH_ENGINE(env);
    jbyteArray bytes = to_bytes(env, data->data, data->data_len);
    if (!bytes) { check_exception(env); return; }
    (*env)->CallVoidMethod(env, g_engine, m_audio_data, bytes, (jint) data->ct, (jlong) data->ntp_time_remote);
    check_exception(env);
    (*env)->DeleteLocalRef(env, bytes);
}

static void cb_audio_flush(void *cls) {
    (void) cls;
    WITH_ENGINE(env);
    (*env)->CallVoidMethod(env, g_engine, m_audio_flush);
    check_exception(env);
}

static void cb_audio_set_volume(void *cls, float volume) {
    (void) cls;
    WITH_ENGINE(env);
    (*env)->CallVoidMethod(env, g_engine, m_volume, (jfloat) volume);
    check_exception(env);
}

/* Rappels que le cœur appelle sans vérifier qu'ils existent : on les fournit tous (vides pour l'instant). */
static double cb_audio_set_client_volume(void *cls) { (void) cls; return 0.0; }   /* 0 dB = volume plein */
static void cb_audio_set_metadata(void *cls, const void *buffer, int buflen) { (void) cls; (void) buffer; (void) buflen; }
static void cb_audio_set_coverart(void *cls, const void *buffer, int buflen) { (void) cls; (void) buffer; (void) buflen; }
static void cb_audio_stop_coverart_rendering(void *cls) { (void) cls; }
static void cb_audio_remote_control_id(void *cls, const char *dacp_id, const char *active_remote) { (void) cls; (void) dacp_id; (void) active_remote; }
static void cb_audio_set_progress(void *cls, uint32_t *start, uint32_t *curr, uint32_t *end) { (void) cls; (void) start; (void) curr; (void) end; }
static void cb_mirror_video_running(void *cls, bool running) { (void) cls; (void) running; }
static void cb_display_pin(void *cls, char *pin) { (void) cls; (void) pin; }
static void cb_export_dacp(void *cls, const char *active_remote, const char *dacp_id) { (void) cls; (void) active_remote; (void) dacp_id; }

/* ---- Vidéo AirPlay : l'iPhone envoie un lien (direct, ou HLS servi en local par le cœur) que lit ExoPlayer. */

static void cb_on_video_play(void *cls, const char *location, const float start) {
    (void) cls;
    pthread_mutex_lock(&g_pb_lock);
    g_pb_duration = 0.0; g_pb_position = -1.0; g_pb_rate = 0.0f;
    pthread_mutex_unlock(&g_pb_lock);
    WITH_ENGINE(env);
    jstring jloc = to_string(env, location);
    (*env)->CallVoidMethod(env, g_engine, m_url_play, jloc, (jfloat) start);
    check_exception(env);
    (*env)->DeleteLocalRef(env, jloc);
}

static void cb_on_video_scrub(void *cls, const float position) {
    (void) cls;
    WITH_ENGINE(env);
    (*env)->CallVoidMethod(env, g_engine, m_url_seek, (jfloat) position);
    check_exception(env);
}

static void cb_on_video_rate(void *cls, const float rate) {
    (void) cls;
    WITH_ENGINE(env);
    (*env)->CallVoidMethod(env, g_engine, m_url_rate, (jfloat) rate);
    check_exception(env);
}

static void cb_on_video_stop(void *cls) {
    (void) cls;
    WITH_ENGINE(env);
    (*env)->CallVoidMethod(env, g_engine, m_url_stop);
    check_exception(env);
}

static void cb_on_video_acquire_playback_info(void *cls, playback_info_t *info) {
    (void) cls;
    pthread_mutex_lock(&g_pb_lock);
    info->duration = g_pb_duration;
    info->position = g_pb_position;
    info->rate = g_pb_rate;
    pthread_mutex_unlock(&g_pb_lock);
    info->seek_start = 0.0;
    info->seek_duration = info->duration > 0.0 ? info->duration : 0.0;
    info->ready_to_play = true;
    info->playback_buffer_empty = false;
    info->playback_buffer_full = true;
    info->playback_likely_to_keep_up = true;
}

/* L'iPhone retire la vidéo de la file : comme UxPlay, on met en pause et on renvoie la position. */
static float cb_on_video_playlist_remove(void *cls) {
    cb_on_video_rate(cls, 0.0f);
    pthread_mutex_lock(&g_pb_lock);
    float position = g_pb_position > 0.0 ? (float) g_pb_position : 0.0f;
    pthread_mutex_unlock(&g_pb_lock);
    return position;
}
static void cb_get_custom_profile(void *cls, const char **profile) { (void) cls; if (profile) *profile = NULL; }

static const char *cb_passwd(void *cls, int *len) {
    (void) cls;
    *len = 0;   /* pas de code d'accès pour le prototype */
    return NULL;
}

/* ------------------------------------------------------------------ JNI */

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    g_vm = vm;
    pthread_key_create(&g_env_key, detach_thread);
    return JNI_VERSION_1_6;
}

static void stop_locked(JNIEnv *env) {
    g_stopping = 1;
    if (g_dnssd) {
        dnssd_unregister_raop(g_dnssd);
        dnssd_unregister_airplay(g_dnssd);
    }
    if (g_raop) {
        raop_destroy(g_raop);   /* arrête aussi le serveur HTTP et les flux */
        g_raop = NULL;
    }
    if (g_dnssd) {
        dnssd_destroy(g_dnssd);
        g_dnssd = NULL;
    }
    mdnsd_android_set_listener(NULL);
    if (g_engine) {
        (*env)->DeleteGlobalRef(env, g_engine);
        g_engine = NULL;
    }
    g_port = 0;
    g_stopping = 0;
}

/**
 * Démarre le récepteur. Renvoie le port TCP (> 0) ou un code d'erreur (< 0).
 * hwAddr : 6 octets (identifiant de l'appareil, stable d'un lancement à l'autre).
 */
JNIEXPORT jint JNICALL
Java_com_screencast_tv_UxPlayEngine_nativeStart(JNIEnv *env, jobject thiz, jstring jname, jbyteArray jhw,
                                                jstring jkeyfile, jint width, jint height, jint fps) {
    pthread_mutex_lock(&g_lock);
    if (g_raop) stop_locked(env);

    jclass cls = (*env)->GetObjectClass(env, thiz);
    m_services_changed = (*env)->GetMethodID(env, cls, "onServicesChanged", "()V");
    m_client = (*env)->GetMethodID(env, cls, "onClient", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Z");
    m_connection = (*env)->GetMethodID(env, cls, "onConnection", "(Z)V");
    m_conn_reset = (*env)->GetMethodID(env, cls, "onConnectionReset", "(I)V");
    m_video_config = (*env)->GetMethodID(env, cls, "onVideoConfig", "(ZIIII)V");
    m_video_data = (*env)->GetMethodID(env, cls, "onVideoData", "([BZJ)V");
    m_video_reset = (*env)->GetMethodID(env, cls, "onVideoReset", "(I)V");
    m_video_flush = (*env)->GetMethodID(env, cls, "onVideoFlush", "()V");
    m_audio_format = (*env)->GetMethodID(env, cls, "onAudioFormat", "(IIZZ)V");
    m_audio_data = (*env)->GetMethodID(env, cls, "onAudioData", "([BIJ)V");
    m_audio_flush = (*env)->GetMethodID(env, cls, "onAudioFlush", "()V");
    m_volume = (*env)->GetMethodID(env, cls, "onVolume", "(F)V");
    m_url_play = (*env)->GetMethodID(env, cls, "onUrlPlay", "(Ljava/lang/String;F)V");
    m_url_seek = (*env)->GetMethodID(env, cls, "onUrlSeek", "(F)V");
    m_url_rate = (*env)->GetMethodID(env, cls, "onUrlRate", "(F)V");
    m_url_stop = (*env)->GetMethodID(env, cls, "onUrlStop", "()V");
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        pthread_mutex_unlock(&g_lock);
        return -10;
    }
    g_engine = (*env)->NewGlobalRef(env, thiz);

    const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
    const char *keyfile = (*env)->GetStringUTFChars(env, jkeyfile, NULL);
    jsize hw_len = (*env)->GetArrayLength(env, jhw);
    char hw[16] = {0};
    if (hw_len > (jsize) sizeof(hw)) hw_len = sizeof(hw);
    (*env)->GetByteArrayRegion(env, jhw, 0, hw_len, (jbyte *) hw);
    char device_id[3 * 16] = {0};
    for (int i = 0; i < hw_len; i++) {
        snprintf(device_id + 3 * i, 4, i + 1 < hw_len ? "%02x:" : "%02x", (unsigned char) hw[i]);
    }

    int result = 0;
    int dnssd_error = 0;
    ntp_global_init();
    mdnsd_android_set_listener(cb_services_changed);

    /* 1. Annonces (préparées par dnssd_mdnsd.c, publiées par Kotlin). Mêmes options que UxPlay. */
    g_dnssd = dnssd_init(name, (int) strlen(name), hw, hw_len, 0, &dnssd_error);
    if (!g_dnssd || dnssd_error) { result = -1; goto done; }
    /* 0 = vidéo AirPlay, 4 = HLS : comme « uxplay -hls ». */
    static const int features_on[] = { 0, 1, 2, 4, 5, 6, 7, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 25, 27, 28, 30 };
    static const int features_off[] = { 3, 8, 23, 24, 26, 29, 31 };
    for (size_t i = 0; i < sizeof(features_on) / sizeof(features_on[0]); i++) dnssd_set_airplay_features(g_dnssd, features_on[i], 1);
    for (size_t i = 0; i < sizeof(features_off) / sizeof(features_off[0]); i++) dnssd_set_airplay_features(g_dnssd, features_off[i], 0);

    /* 2. Serveur AirPlay. */
    raop_callbacks_t cbs;
    memset(&cbs, 0, sizeof(cbs));
    cbs.audio_process = cb_audio_process;
    cbs.video_process = cb_video_process;
    cbs.video_pause = cb_video_pause;
    cbs.video_resume = cb_video_resume;
    cbs.conn_feedback = cb_conn_feedback;
    cbs.conn_reset = cb_conn_reset;
    cbs.video_reset = cb_video_reset;
    cbs.video_set_codec_and_size = cb_video_set_codec_and_size;
    cbs.conn_init = cb_conn_init;
    cbs.conn_destroy = cb_conn_destroy;
    cbs.audio_flush = cb_audio_flush;
    cbs.video_flush = cb_video_flush;
    cbs.audio_set_volume = cb_audio_set_volume;
    cbs.audio_get_format = cb_audio_get_format;
    cbs.report_client_request = cb_report_client;
    cbs.passwd = cb_passwd;
    cbs.audio_set_client_volume = cb_audio_set_client_volume;
    cbs.audio_set_metadata = cb_audio_set_metadata;
    cbs.audio_set_coverart = cb_audio_set_coverart;
    cbs.audio_stop_coverart_rendering = cb_audio_stop_coverart_rendering;
    cbs.audio_remote_control_id = cb_audio_remote_control_id;
    cbs.audio_set_progress = cb_audio_set_progress;
    cbs.mirror_video_running = cb_mirror_video_running;
    cbs.display_pin = cb_display_pin;
    cbs.export_dacp = cb_export_dacp;
    cbs.on_video_play = cb_on_video_play;
    cbs.on_video_scrub = cb_on_video_scrub;
    cbs.on_video_rate = cb_on_video_rate;
    cbs.on_video_stop = cb_on_video_stop;
    cbs.on_video_acquire_playback_info = cb_on_video_acquire_playback_info;
    cbs.on_video_playlist_remove = cb_on_video_playlist_remove;
    cbs.get_custom_profile = cb_get_custom_profile;

    g_raop = raop_init(&cbs);
    if (!g_raop) { result = -2; goto done; }
    raop_set_log_callback(g_raop, cb_log, NULL);
    raop_set_log_level(g_raop, LOGGER_INFO);
    if (raop_init2(g_raop, 1, device_id, keyfile)) { free(g_raop); g_raop = NULL; result = -3; goto done; }
    raop_set_plist(g_raop, "hls", 1);
    raop_set_lang(g_raop, "fr", "fr", "fr");   /* le cœur garde les pointeurs : chaînes constantes */
    if (width > 0) raop_set_plist(g_raop, "width", width);
    if (height > 0) raop_set_plist(g_raop, "height", height);
    if (fps > 0) { raop_set_plist(g_raop, "refreshRate", fps); raop_set_plist(g_raop, "maxFPS", fps); }

    unsigned short tcp[2] = { 0, 0 };
    unsigned short udp[3] = { 0, 0, 0 };
    raop_set_tcp_ports(g_raop, tcp);
    raop_set_udp_ports(g_raop, udp);
    unsigned short port = raop_get_port(g_raop);
    if (raop_start_httpd(g_raop, &port) < 0) { result = -4; goto done; }
    raop_set_port(g_raop, port);
    g_port = port;
    raop_set_dnssd(g_raop, g_dnssd);   /* fixe aussi la clé publique « pk » des annonces */

    /* 3. Annonces _raop._tcp et _airplay._tcp sur le même port. */
    if (dnssd_register_raop(g_dnssd, port) || dnssd_register_airplay(g_dnssd, port)) { result = -5; goto done; }
    ALOGI("UxPlay receiver started on port %u", port);
    result = port;

done:
    (*env)->ReleaseStringUTFChars(env, jname, name);
    (*env)->ReleaseStringUTFChars(env, jkeyfile, keyfile);
    if (result < 0) {
        ALOGE("UxPlay start failed: %d", result);
        stop_locked(env);
    }
    pthread_mutex_unlock(&g_lock);
    return result;
}

JNIEXPORT void JNICALL
Java_com_screencast_tv_UxPlayEngine_nativeStop(JNIEnv *env, jobject thiz) {
    (void) thiz;
    pthread_mutex_lock(&g_lock);
    stop_locked(env);
    pthread_mutex_unlock(&g_lock);
}

/** Après une coupure (conn_reset) : comme UxPlay, on relance le serveur HTTP sur le même port. */
JNIEXPORT void JNICALL
Java_com_screencast_tv_UxPlayEngine_nativeRestartHttpd(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;
    pthread_mutex_lock(&g_lock);
    if (g_raop) {
        raop_stop_httpd(g_raop);
        raop_remove_known_connections(g_raop);
        unsigned short port = g_port;
        raop_start_httpd(g_raop, &port);
        raop_set_port(g_raop, port);
        g_port = port;
    }
    pthread_mutex_unlock(&g_lock);
}

/** Position / durée (secondes) et vitesse du lecteur ; durée < 0 = vidéo terminée (l'iPhone arrête). */
JNIEXPORT void JNICALL
Java_com_screencast_tv_UxPlayEngine_nativeSetPlaybackInfo(JNIEnv *env, jobject thiz, jdouble duration,
                                                          jdouble position, jfloat rate) {
    (void) env; (void) thiz;
    pthread_mutex_lock(&g_pb_lock);
    g_pb_duration = duration;
    g_pb_position = position;
    g_pb_rate = rate;
    pthread_mutex_unlock(&g_pb_lock);
}

/** Annonce à publier : { type, nom, port, txt } ou null si elle doit être retirée. */
JNIEXPORT jobjectArray JNICALL
Java_com_screencast_tv_UxPlayEngine_nativeGetService(JNIEnv *env, jobject thiz, jint which) {
    (void) thiz;
    mdnsd_service_t service;
    if (!mdnsd_android_get(which, &service)) return NULL;
    jclass object_class = (*env)->FindClass(env, "java/lang/Object");
    jclass integer_class = (*env)->FindClass(env, "java/lang/Integer");
    jmethodID value_of = (*env)->GetStaticMethodID(env, integer_class, "valueOf", "(I)Ljava/lang/Integer;");
    jobjectArray out = (*env)->NewObjectArray(env, 4, object_class, NULL);
    (*env)->SetObjectArrayElement(env, out, 0, (*env)->NewStringUTF(env, service.type));
    (*env)->SetObjectArrayElement(env, out, 1, (*env)->NewStringUTF(env, service.name));
    (*env)->SetObjectArrayElement(env, out, 2, (*env)->CallStaticObjectMethod(env, integer_class, value_of, (jint) service.port));
    (*env)->SetObjectArrayElement(env, out, 3, to_bytes(env, service.txt.bytes, service.txt.length));
    return out;
}
