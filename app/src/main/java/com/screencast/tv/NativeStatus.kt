package com.screencast.tv

data class ScreenCastStatus(
    val serviceActive: Boolean = false,
    val dlna: String = "Initialisation…",
    val airPlay: String = "Initialisation…",
    val mirroring: String = "Initialisation…",
    val hasMedia: Boolean = false,
    val isPlaying: Boolean = false,
    val detail: String? = null,
    /** Recopie d'écran AirPlay en cours (affichage plein écran). */
    val mirrorActive: Boolean = false,
    val mirrorWidth: Int = 1920,
    val mirrorHeight: Int = 1080,
    /** Appareil AirPlay connecté (nom envoyé par l'iPhone / le Mac). */
    val airPlayClient: String? = null,
    /** Code à saisir sur l'iPhone quand AirPlay demande un code. */
    val pinCode: String? = null,
    /** Dernière vidéo impossible à lire (affiché sur l'accueil jusqu'à la lecture suivante). */
    val playbackError: String? = null,
    /** Titre de la vidéo en cours (métadonnées DLNA, nom du fichier, ou appareil AirPlay d'origine). */
    val mediaTitle: String? = null,
    /** Le rapport « Un problème ? » a été ouvert sur un téléphone. */
    val diagnosticViewed: Boolean = false
)
