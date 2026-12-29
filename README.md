# AmbiHue Sync

**Votre Philips Ambilight, étendu à vos lampes Philips Hue — directement depuis la TV.**

AmbiHue Sync est une application légère pour téléviseurs Philips Android TV / Google TV équipés d'Ambilight.
Elle lit les couleurs Ambilight de la TV et les diffuse en temps réel vers vos lampes Philips Hue environnantes :
sans PC, sans boîtier supplémentaire, sans cloud.

<p align="center"><img src="docs/screenshots/tv-ready.jpg" width="720" alt="Écran TV : Tout est prêt"></p>

## Fonctionnalités

- **Suit l'Ambilight automatiquement.** Allumez l'Ambilight et vos lampes Hue suivent l'image (~25 images/s, transitions douces et réactivité sur les changements de scène). Éteignez-le (ou la TV) et Hue reprend la main en restaurant votre scène précédente.
- **Interface bilingue Français / Anglais.** Détection automatique sur la TV et sur la page web de réglage.
- **Pilotage à la télécommande sur la TV.** 3 boutons accessibles aux flèches directement sur l'écran d'accueil : *Pause / Reprendre*, *Changer de profil* et *Renouveler le QR code* (confirmation en 2 étapes).
- **Assistant et réglages sur téléphone.** Scannez le QR code affiché sur la TV pour configurer votre pont Hue, votre espace de divertissement et la taille du téléviseur. L'interface web locale (protégée par jeton secret) s'organise autour d'une **barre de navigation en 4 onglets** (*Accueil*, *Couleurs*, *Lampes*, *Système*) au style **Ambilight** (fond sombre cinéma ou clair, filet spectral discret et halo d'ambiance diffus adapté en direct aux bords de la TV).
- **Profils et réglages avancés.**
  - Profils prédéfinis (*Cinéma*, *Jeux / Sport*, *Soirée douce*, *Nuit*, *Standard*) et profils personnalisés.
  - Export et import de la configuration au format JSON.
  - Contrôles individuels par lampe (activation et gain) et bouton **Identifier** pour faire clignoter une lampe et la repérer immédiatement.
  - Courbe de réponse lumineuse interactive, option *Préserver les teintes* (> 100 %), plancher noir OLED avec teinte chaude et mode nuit automatique.
- **Aperçu en direct « Salon 2.5D ».** Visualisation fidèle en temps réel de votre salon, de la TV, du halo Ambilight et de vos lampes placées d'après les vraies coordonnées 3D `(x, y, z)` de votre espace Philips Hue. Quatre vues disponibles (*Pièce 2.5D*, *Angle 3/4*, *Face*, *Dessus*), moteur optimisé en 2 couches (décor construit une seule fois, seules les lumières changent en direct), bandeaux multi-segments en ruban dégradé continu, indicateur des lampes désactivées et pastilles cliquables pour faire clignoter chaque lampe.
- **Bandeaux lumineux Gradient.** Prise en charge *Rapide* (3 segments via le flux Entertainment) ou *Précis* (5 points de couleur), centrés automatiquement sous la TV.
- **Console de diagnostic.** Mesures en direct (cadence, latence, état des lectures, journal des erreurs récentes) et copie rapide du rapport.
- **Automatisation & raccourcis.** Point d'entrée `POST /api/toggle` avec générateur de commandes prêt à copier pour **Android**, **Home Assistant** et `curl`.
- **Sécurité locale renforcée.** Page accessible uniquement sur le réseau local (rejet des IP publiques, validation anti-DNS Rebinding `Host`/`Origin` et Fetch Metadata strict) avec jeton CSPRNG transmis uniquement par fragment `#t=` puis en-tête `X-Token`, protection contre le brute-force et les connexions lentes (Slowloris), chiffrement local des secrets via **Android Keystore (AES-256-GCM)**, épinglage TLS TOFU (SHA-256) sur les certificats de la TV et du pont Hue, protection SSRF stricte (exclusion loopback/cloud), en-têtes CSP à empreinte SHA-256 avec Trusted Types (`require-trusted-types-for 'script'`), interface sans aucun `.innerHTML`, exclusion des sauvegardes Android automatiques et build release minifié avec R8.

## Prérequis

- Téléviseur Philips Android TV / Google TV avec Ambilight
- Pont Philips Hue (modèle carré) avec lampes couleur ou bandeaux Gradient
- Un *Espace de divertissement* configuré dans l'application Philips Hue (l'assistant explique comment le créer et y placer les lampes)
- Téléviseur, pont Hue et téléphone sur le même réseau local

## Installation

1. Sur la TV, activez les options développeur : *Paramètres → Système → À propos →* appuyez 7 fois sur **Numéro de build**.
   Activez ensuite le **Débogage USB / Réseau** dans *Paramètres → Système → Options pour les développeurs*.
2. Installez **Android Platform Tools** (`adb`) sur votre ordinateur (Windows ou Linux).
3. Téléchargez `AmbiHueSync.apk` depuis la [dernière release](../../releases/latest) et installez-le :
   ```bash
   adb connect 192.168.1.50:5555
   adb install -r AmbiHueSync.apk
   ```
   Remplacez l'adresse IP par celle de votre TV et acceptez l'autorisation à l'écran.
4. Ouvrez **AmbiHue Sync** depuis la liste des applications du téléviseur.

## Configuration initiale

La TV affiche un QR code. Scannez-le avec votre téléphone et suivez les étapes :

<p align="center"><img src="docs/screenshots/tv-welcome.jpg" width="720" alt="Écran TV : Bienvenue, scannez le QR code"></p>

| Bienvenue | 1 · Pont Hue | 2 · Espace de divertissement |
|:-:|:-:|:-:|
| <img src="docs/screenshots/phone-1-welcome.png" width="240"> | <img src="docs/screenshots/phone-2-bridge.png" width="240"> | <img src="docs/screenshots/phone-3-area.png" width="240"> |
| Ce qu'il vous faut | Appuyez sur le bouton du pont | Choisissez la zone (avec guide Hue) |

| 3 · Appairer la TV | 4 · Taille de la TV | 5 · Essayer |
|:-:|:-:|:-:|
| <img src="docs/screenshots/phone-4-tv-pairing.png" width="240"> | <img src="docs/screenshots/phone-5-tv-size.png" width="240"> | <img src="docs/screenshots/phone-6-test.png" width="240"> |
| Saisissez le code affiché sur la TV | Préremplie d'après le modèle | Activez l'Ambilight |

## Utilisation

Utilisez l'Ambilight comme d'habitude : vos lampes Hue se synchronisent automatiquement.
Pour ajuster les réglages plus tard, ouvrez l'application sur la TV et scannez le QR code (ou ajoutez la page à l'écran d'accueil de votre téléphone).

<p align="center"><img src="docs/screenshots/phone-7-settings.png" width="240" alt="Réglages"></p>

> **Astuce placement :** l'aperçu *Salon 2.5D* reprend automatiquement la position de chaque lampe configurée dans votre *Espace de divertissement* Philips Hue. Si une lampe semble légèrement décalée par rapport à la réalité, déplacez-la dans l'application Philips Hue et la nouvelle position apparaîtra immédiatement dans AmbiHue Sync.

## Historique des versions

### `v0.8.1`
- **Correction du blocage `thread interrupted` au démarrage (`SyncService.kt`)** : remplacement des `worker.interrupt()` lors des changements de réglages, changements d'espace ou réveils écran par un réveil coopératif (`SyncWakeup`) qui conserve la veille TV zéro CPU (`awaitWhile`) tout en ne coupant plus jamais les appels réseau OkHttp/DTLS en cours, avec reprise propre si un redémarrage survient pendant l'initialisation.
- **Correction du gel infini lors de la connexion DTLS Hue (`Hue.kt`)** : configuration explicite d'un délai maximal de 5 s (`getHandshakeTimeoutMillis = 5000`, renvoi 500 ms) sur le client DTLS BouncyCastle (qui attendait indéfiniment par défaut avec `0`), conservation stricte des suites AEAD `GCM`, et nettoyage/restauration du pont Hue protégés contre les interruptions.
- **Salon 2.5D adapté aux 8 ampoules des 2 appliques (`index.html`)** : ancrage des 8 spots (4 sur le mur TV : `Mur TV amp Gauche`, `Mur TV MG`, `Mur TV MD`, `Mur TV amp droite` ; 4 sur le mur canapé : `Mur canapé Amp Gauche`, `Mur canapé MG`, `Mur canapé MD`, `Mur canapé Amp Droite`, avec compatibilité anciens noms et espaces finaux), masquage automatique des ampoules grises décoratives dès qu'une ampoule Hue occupe la douille intérieure, et rayons ajustés pour 4 spots côte à côte dans les 4 vues (*Pièce 2.5D*, *Angle 3/4*, *Face*, *Dessus*).
- **Tests renforcés** : ajout de tests unitaires et d'intégration pour les 8 ampoules avec `Hue.Catalog`, le timeout DTLS fini `GCM`, `SyncWakeup` (temporisé + veille passive) et la classification des erreurs d'interruption (94/94 tests verts + E2E Playwright Trusted Types 8 ampoules).

### `v0.8.0`
- **Veille TV zéro CPU & reprise instantanée** : lorsque la TV est en veille ou que la synchronisation est en pause, le service passe désormais en attente passive (0 réveil/heure au lieu de 43 200 réveils/jour) et reprend instantanément dès le réveil ou un changement de réglage.
- **Démarrage 3× plus rapide & pont Hue préservé** : regroupement des requêtes CLIP v2 au lancement d'une session (`Hue.Catalog`, de 17 requêtes HTTPS redondantes à 6), réutilisation de la session TLS/Digest avec la TV en attente d'Ambilight (-50 % de requêtes) et cache MD5/HA2 dans `JointSpace`.
- **Chiffrement Keystore sans latence** : mise en cache en mémoire des secrets déchiffrés et de la clé `AndroidKeyStore`, avec initialisation paresseuse au démarrage (zéro appel IPC TEE sur le fil d'interface).
- **Boucle temps réel 25 Hz ultra-légère** : réutilisation des buffers mémoire dans `Mapper` et `Smoother` (zéro copie de table pour le bord virtuel bas sur TV 3 côtés), calcul des bandeaux Gradient 5 points cadencé à 3 Hz avec pré-contrôle avant construction JSON, afin d'éviter toute pause GC pendant la lecture vidéo 4K/HDR.
- **Robustesse réseau & interface TV fluide** : backoff exponentiel borné (2 s → 30 s) en cas de coupure réseau/pont Hue, arrêt propre de la session et restauration des lampes si la TV ne répond plus, génération du QR code et détection IP déportées hors du Main Thread TV, arrêt automatique des threads HTTP inactifs (`allowCoreThreadTimeOut`) et support `ETag`/`304` + compression `gzip` (-75 % de données) sur la page web mobile.

### `v0.7.2`
- **Épinglage TLS automatique (TOFU) & chiffrement DTLS moderne** : les certificats auto-signés du pont Hue et du téléviseur Philips sont désormais mémorisés par empreinte SHA-256 dès l'appairage (et vérifiés en temps constant à chaque connexion), empêchant tout détournement sur le réseau local. Le flux Hue Entertainment n'autorise plus que les suites AEAD modernes (`GCM`) sans repli `CBC`.
- **Chiffrement des secrets via Android Keystore** : les identifiants TV, clés Hue (`app_key`, `client_key`) et jeton web sont désormais chiffrés localement en AES-256-GCM via `AndroidKeyStore`, avec migration transparente au premier lancement.
- **Protection renforcée du serveur web local** : validation stricte des en-têtes `Host` (anti-DNS Rebinding, HTTP `421`) et `Origin`, blocage `same-site` / `cross-site`, rejet des connexions hors réseau local, délai global anti-Slowloris (`408`), limite de connexions simultanées par appareil et limitation de débit anti-brute-force (`429`).
- **Jeton secret protégé & commandes d'automatisation sécurisées** : le QR code transmet désormais le jeton dans le fragment `#t=` (jamais envoyé dans l'URL au serveur) et l'API exige l'en-tête `X-Token`. Les extraits copiables pour `curl` et Home Assistant échappent proprement les caractères spéciaux.
- **Moindre privilège, SSRF & validation stricte** : retrait des permissions réseau inutilisées du manifeste, demande de droits TV en lecture seule par défaut (avec repli automatique si le téléviseur exige l'accès complet), exclusion stricte des adresses loopback et métadonnées cloud (`isLocalLanIpLiteral`), et validation bornée des profils et noms de lampes importés.
- **Build release durci, dépendances à jour & CI sécurisée** : activation de R8 (minification + suppression des logs `Log.v`/`d`/`i` en release), mise à jour de BouncyCastle (`1.87`), ZXing (`3.6.0`) et `org.json` (`20261213`), épinglage par empreinte SHA des actions GitHub avec permissions minimales (`contents: read`), et vérification SHA-256 dans `build-apk.ps1`.

### `v0.7.1`
- **Durcissement sécurité complet de l'interface web (zéro `.innerHTML`)** : suppression totale des insertions HTML par chaîne de caractères dans toute l'application (assistant de configuration, 4 onglets, courbe de réponse, console de diagnostic, lampes, profils et Salon 2.5D). Tous les éléments et formes SVG sont désormais créés nativement via les API DOM/SVG (`createElement`, `createElementNS`, `textContent`, `replaceChildren`), rendant toute injection DOM/XSS structurellement impossible — même face à des noms de lampes, d'espaces ou de profils contenant des caractères spéciaux.
- **Activation de Trusted Types dans la CSP** : `WebConfig` envoie désormais `require-trusted-types-for 'script'` en plus de l'empreinte SHA-256 du script unique, afin que le navigateur bloque nativement toute régression future.
- **Tests anti-XSS statiques** : ajout dans `WebConfigIntegrationTest` de vérifications automatiques garantissant l'absence de tout sink DOM XSS (`.innerHTML`, `.outerHTML`, `insertAdjacentHTML`, `DOMParser`, `document.write`, `eval`, `new Function`) et la présence de `require-trusted-types-for 'script'`.

### `v0.7.0`
- **Salon 2.5D fidèle en 4 vues** : ajout de la vue **Angle 3/4** en plus de *Pièce 2.5D*, *Face* et *Dessus*, avec représentation détaillée du salon (canapé velours côtelé beige à 2 assises avec méridienne et traversin, table basse haricot en chêne à 3 pieds, meuble TV à lattes, carrelage à 45°, fenêtre asymétrique et porte-fenêtre à gauche, pièce ouverte à droite, 2 appliques symétriques à 4 spots mur TV / mur arrière).
- **Ancrage hybride intelligent** : les 4 ampoules murales s'alignent proprement sur les spots des 2 appliques, et toute ampoule déplacée (ou toute nouvelle lampe / bandeau Gradient) se détache automatiquement vers ses vraies coordonnées 3D Hue en direct ; l'indicateur « Mur arrière » se masque automatiquement s'il n'y a plus d'ampoule arrière.
- **Optimisation 2 couches** : le décor et le mobilier ne sont construits qu'une seule fois au changement de vue ; les rafraîchissements en direct (toutes les 450 ms) ne mettent à jour que les halos, les ampoules et les couleurs des pastilles en place, avec gestionnaires de clic délégués.

### `v0.6.0`
- **Navigation par barre inférieure à 4 onglets** : fin du long défilement unique — accès direct au pouce à *Accueil* (état, Pause/Reprendre, Salon 2.5D, profils, déclenchement), *Couleurs* (luminosité, courbe, bandeau LED, mode nuit, réglages fins), *Lampes* (espace, taille TV, réglages et identification par lampe) et *Système* (diagnostic, raccourcis, sauvegarde JSON, connexions, aide).
- **Habillage « Ambilight Cinéma »** : palette sombre cinéma / claire lisible, accent bleu azur lumineux, filet spectral Ambilight discret en bordure de barre, courbe de réponse colorée en dégradé Ambilight et halo d'ambiance diffus en haut de page qui reflète en temps réel les bords gauche et droit de la TV sur *Accueil*.
- **Interrogation réseau strictement à la demande** : la lecture en direct du Salon 2.5D s'arrête dès que vous quittez l'onglet *Accueil* ou passez la page en arrière-plan (idem pour le diagnostic hors onglet *Système*).

### `v0.5.2`
- **Nouvel aperçu en direct « Salon 2.5D »** : rendu en perspective sobre et lisible sur fond anthracite mat avec halo Ambilight diffus autour du téléviseur (bascule *Pièce 2.5D*, *Face*, *Dessus*).
- **Placement fidèle des lampes** : projection 3D exacte des coordonnées Hue `(x, y, z)` par rapport au centre de la TV, avec tiges verticales et ombres au sol pour situer hauteur et profondeur.
- **Actualisation automatique des déplacements** : lorsque l'aperçu Salon 2.5D est ouvert, un déplacement, ajout ou retrait de lampe dans l'app Philips Hue est détecté automatiquement (toutes les 3 s, sans requête en tâche de fond quand l'aperçu est fermé) et met à jour la scène 2.5D ainsi que la correspondance Ambilight sans redémarrer la synchronisation. Les positions sont aussi rechargées à chaque démarrage de session.
- **Bandeaux Gradient en ruban continu** : les segments appartenant à un même bandeau sont affichés sous forme de ruban lumineux dégradé unique (ordonné par canal pour supporter aussi les bandeaux verticaux, latéraux ou en U).
- **Pastilles cliquables & lampes désactivées** : pastilles couleur sous le schéma (clic pour identifier la lampe sans surcharger la scène) et indicateur visuel barré/atténué pour les lampes désactivées.

### `v0.5.1`
- Extraction complète des coordonnées 3D Hue `(x, y, z)` dans `LiveVisualizer` (profondeur `y` par défaut sur le mur TV si absente).
- Ajout d'une vue pièce de dessus (*Pièce (dessus)*) et proportions plus réalistes autour du téléviseur.

### `v0.5.0`
- **Contrôles TV à la télécommande (D-pad)** : boutons *Pause / Reprendre*, changement rapide de profil et renouvellement du QR code avec confirmation en 2 étapes.
- **Aperçu en direct (`GET /api/live`)** : visualisation temps réel des bords Ambilight et des canaux Hue.
- **Identification visuelle par lampe (`POST /api/lights/identify`)** : clignotement blanc en direct via le flux Entertainment (ou secours CLIP v2 hors synchronisation).
- **Générateur de raccourcis (`POST /api/toggle`)** : extraits prêts à l'emploi pour Android, Home Assistant et `curl`.

### `v0.4.0`
- **Sécurité renforcée** : protection SSRF (réseau local uniquement), CSP avec empreinte SHA-256 du script, vérification Fetch Metadata, contrôle strict des méthodes HTTP et tailles de requêtes/en-têtes, pool réseau borné, exclusion des sauvegardes Android, jeton CSPRNG synchronisé et retour arrière DTLS en cas d'erreur.
- **Fiabilité & performance** : corrections de bogues, réduction des allocations dans la boucle temps réel et mise en pause propre selon le cycle de vie de l'application.

### `v0.3.0`
- **Console de diagnostic en direct** : cadence, latence, statistiques de lecture et erreurs récentes.
- **Courbe de réponse lumineuse interactive** : aperçu visuel immédiat de l'impact du gamma, du gain et du plancher noir.
- Option **Préserver les teintes** (au-delà de 100 % de luminosité).
- Bouton rapide **Pause / Reprendre** dans l'interface web.
- Support **PWA** (manifest et icône pour installation sur l'écran d'accueil) et **renouvellement du jeton QR**.

### `v0.2.0`
- **Profils (presets)** : profils intégrés et profils personnalisés (création, sélection, suppression).
- **Export / import JSON** de la configuration complète.
- **Contrôles par lampe** : activation individuelle et réglage de gain.
- **Plancher noir OLED** avec option de teinte chaude.
- **Mode nuit automatique** programmable (horaires et réductions de luminosité/blanc).
- Ajout d'une suite complète de tests unitaires et d'intégration couvrant les cas nuls et limites.

### `v0.1.0`
- Localisation française de l'écran TV et de l'interface web.
- Portage des réglages fins depuis le prototype.
- Fermeture propre des connexions HTTPS Hue et garde-fous de sécurité initiaux.
- Mise en place de l'intégration continue (tests et lint) sur la branche `feature/adaptation`.

## Compiler depuis les sources

GitHub Actions compile l'APK à chaque push et l'attache aux releases créées sur un tag `v*`.
En local : ouvrez `android/` dans Android Studio, ou lancez `gradle assembleRelease` avec JDK 17 et le SDK Android.

## Crédits

Le protocole d'appairage TV s'appuie sur le projet public [Pylips](https://github.com/eslavnov/pylips).

## Licence

MIT — voir [LICENSE](LICENSE).

---
<sub>Projet non officiel, non affilié à ni approuvé par Philips, TP Vision ou Signify.
Philips, Ambilight et Hue sont des marques déposées de leurs propriétaires respectifs.</sub>
