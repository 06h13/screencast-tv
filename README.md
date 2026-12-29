# ScreenCast — récepteur AirPlay et DLNA pour Android TV

Appli Android TV / Google TV qui reçoit la recopie d'écran et les vidéos envoyées depuis un iPhone, un iPad, un Mac (AirPlay) ou un PC et des applis DLNA (Windows « Caster sur l'appareil », VLC, BubbleUPnP…). Nom annoncé sur le réseau : **TV**.

Google Cast n'est pas pris en charge : les TV Android ont déjà le Chromecast intégré.

## Fonctionnement

| Fichier | Rôle |
|---|---|
| `MainActivity.kt` | Interface TV : accueil, recopie plein écran, lecteur vidéo et ses commandes, écran « Un problème ? » |
| `ScreenCastReceiverService.kt` | Service de premier plan : récepteur DLNA (SSDP, SOAP, événements GENA, port HTTP 49595), lecteur ExoPlayer, surveillance du réseau |
| `UxPlayEngine.kt` / `AirPlayEngine.kt` | Récepteur AirPlay : démarre le cœur natif, publie les annonces réseau (NsdManager), relaie recopie, son et vidéos |
| `app/src/main/cpp/` | Cœur AirPlay en C : `lib/` d'UxPlay (`uxplay/`), libplist (`libplist/`), pont JNI et annonces (`android/`) |
| `MirrorRenderer.kt` / `MirrorAudio.kt` | Décodage de la recopie (H.264/HEVC) et du son (AAC-ELD, AAC-LC) |
| `GenaEvents.kt` | Notifications d'état DLNA aux contrôleurs abonnés |
| `Diag.kt` / `DiagnosticReport.kt` | Journal anonymisé et rapport consultable depuis le téléphone (QR code) |
| `BootReceiver.kt` | Démarre le récepteur avec la TV |

## Compilation

Prérequis : JDK 17 ou 21 (Gradle 8.13 ne fonctionne pas avec Java 25), Android SDK 36, NDK 28.2.13676358 et CMake 3.31.6 (installés par Android Studio, SDK Manager → SDK Tools).

```powershell
.\gradlew.bat assembleDebug
```

- Version Play Store : `.\gradlew.bat bundleRelease`. La signature est lue dans `keystore.properties` (hors Git, voir `keystore.properties.example`).
- Dans Android Studio : ouvrir **ce** dossier, et après toute modification faite en dehors de l'IDE, faire File → Reload All from Disk.

## Tests

Scripts dans `tools\`, à lancer depuis un PC du même réseau que la TV (adresse par défaut dans les scripts) :

- `connecter-shield.cmd` : connexion adb sans fil à la TV de test ;
- `lancer-test-dlna.cmd` : batterie complète du récepteur DLNA ;
- `lancer-test-lecture.cmd`, `test-pause.cmd`, `lancer-test-endurance.cmd` (20 min de lecture) ;
- `verifier-diagnostic.cmd` : rapport « Un problème ? ».

## Licence

ScreenCast est un logiciel libre sous **GNU GPL v3** (fichier `LICENSE`), parce qu'il intègre le cœur AirPlay d'[UxPlay](https://github.com/FDH2/UxPlay) (GPL v3, voir `app/src/main/cpp/uxplay/LICENSE` et `SOURCE.txt`). libplist est sous LGPL 2.1 (`app/src/main/cpp/libplist/COPYING.LESSER`), OpenSSL 1.1.1w sous licence OpenSSL/SSLeay (`app/src/main/cpp/third_party/openssl/LICENSE`), compilé en statique par `tools/openssl/build-openssl.sh` à partir des sources officielles.

Toute version distribuée (Play Store compris) doit rester accompagnée de son code source complet sous la même licence : le dépôt doit donc être public au moment de la publication.
