#ifndef SCREENCAST_MDNSD_ANDROID_H
#define SCREENCAST_MDNSD_ANDROID_H

#include "../uxplay/mdnsd/mdnsd.h"

#define MDNSD_ANDROID_AIRPLAY 0
#define MDNSD_ANDROID_RAOP    1

typedef void (*mdnsd_android_changed_cb)(void);

/* Appelé quand les annonces changent (publication ou retrait). */
void mdnsd_android_set_listener(mdnsd_android_changed_cb cb);

/* Copie l'annonce demandée ; renvoie 1 si elle doit être publiée. */
int mdnsd_android_get(int which, mdnsd_service_t *out);

#endif
