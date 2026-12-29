/*
 * ScreenCast — remplaçant Android de uxplay/lib/mdnsd/mdnsd.c.
 *
 * UxPlay prépare lui-même les annonces (_airplay._tcp et _raop._tcp, avec leurs champs TXT)
 * dans dnssd_mdnsd.c. Sur Android, le port 5353 appartient au système : au lieu d'émettre
 * nous-mêmes, on garde la dernière version des annonces ici et Kotlin les publie avec NsdManager.
 *
 * Licence : GPLv3 (comme UxPlay).
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <pthread.h>

#include "../uxplay/mdnsd/mdnsd.h"
#include "mdnsd_android.h"

struct mdnsd_s {
    char host_name[MDNSD_MAX_NAME];
};

static pthread_mutex_t services_lock = PTHREAD_MUTEX_INITIALIZER;
static mdnsd_service_t current_airplay;
static mdnsd_service_t current_raop;
static mdnsd_android_changed_cb changed_cb = NULL;

void mdnsd_android_set_listener(mdnsd_android_changed_cb cb) {
    changed_cb = cb;
}

int mdnsd_android_get(int which, mdnsd_service_t *out) {
    pthread_mutex_lock(&services_lock);
    *out = (which == MDNSD_ANDROID_AIRPLAY) ? current_airplay : current_raop;
    pthread_mutex_unlock(&services_lock);
    return out->registered;
}

int mdnsd_txt_add(mdnsd_txt_t *txt, const char *key, const char *value) {
    char item[256];
    int length = snprintf(item, sizeof(item), "%s=%s", key, value ? value : "");
    if (length < 0 || length > 255 || txt->length + length + 1 > (int) sizeof(txt->bytes)) {
        return -1;
    }
    txt->bytes[txt->length++] = (unsigned char) length;
    memcpy(txt->bytes + txt->length, item, (size_t) length);
    txt->length += length;
    return 0;
}

mdnsd_t *mdnsd_init(const char *host_name) {
    mdnsd_t *mdnsd = calloc(1, sizeof(*mdnsd));
    if (!mdnsd) return NULL;
    snprintf(mdnsd->host_name, sizeof(mdnsd->host_name), "%s", host_name && *host_name ? host_name : "ScreenCast.local");
    return mdnsd;
}

void mdnsd_destroy(mdnsd_t *mdnsd) {
    free(mdnsd);
}

int mdnsd_start(mdnsd_t *mdnsd) {
    (void) mdnsd;
    return 0;
}

void mdnsd_stop(mdnsd_t *mdnsd) {
    (void) mdnsd;
}

void mdnsd_set_services(mdnsd_t *mdnsd, const mdnsd_service_t *airplay, const mdnsd_service_t *raop) {
    (void) mdnsd;
    pthread_mutex_lock(&services_lock);
    if (airplay) current_airplay = *airplay; else memset(&current_airplay, 0, sizeof(current_airplay));
    if (raop) current_raop = *raop; else memset(&current_raop, 0, sizeof(current_raop));
    pthread_mutex_unlock(&services_lock);
}

void mdnsd_announce(mdnsd_t *mdnsd, uint32_t ttl) {
    (void) mdnsd;
    (void) ttl;
    if (changed_cb) changed_cb();
}

void mdnsd_goodbye(mdnsd_t *mdnsd, const mdnsd_service_t *service) {
    (void) mdnsd;
    (void) service;
    /* set_services suit immédiatement avec registered = 0 : Kotlin retire l'annonce au prochain changement. */
    if (changed_cb) changed_cb();
}
