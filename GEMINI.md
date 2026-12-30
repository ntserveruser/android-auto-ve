# Instructions pour l'agent (certificat MITM)

Ce fichier décrit **la seule tâche restante** : donner à l'app le bon certificat pour que la
voiture accepte la session TLS. Le reste de l'app fonctionne et ne doit pas changer de comportement.

## Ce que fait l'app

`android-auto-ve` relaie Android Auto entre la voiture (câble USB, protocole AOA) et le serveur
« unité principale » de l'app Android Auto du téléphone (`127.0.0.1:5277`), sans root ni tablette.
Au passage, elle déclare la voiture comme véhicule électrique (profil VE) et y injecte le niveau de
batterie, pour les itinéraires VE de Google Maps. Tout le code utile est en **Java**, dans
`app/src/main/java/com/aaproxy/ev/` (noyau protocole dans `core/`).

La session est un double TLS 1.2 :

- **côté voiture** : l'app est serveur TLS et présente l'identité **md** (`md_cert.pem` + `md_key.pem`,
  construite dans `Relay.Keys.asPhone`) ;
- **côté téléphone** : l'app est client TLS vers le serveur local de Gearhead et présente l'identité
  **hu** (`hu_cert.pem` + `hu_key.pem`, dans `Relay.Keys.asCar`).

Les clés sont chargées dans `RelayService.keys(Context)` :

```java
static Relay.Keys keys(Context c) throws Exception {
    return new Relay.Keys(asset(c, "md_cert.pem"), asset(c, "md_key.pem"),
            asset(c, "hu_cert.pem"), asset(c, "hu_key.pem"));
}
```

Aujourd'hui ces quatre fichiers sont des **certificats publics statiques** (référence « Google
Automotive Link », dans `certs/`). Ils marchent sur beaucoup de voitures, mais **certaines voitures
d'après 2020 refusent le certificat md public** : la session s'arrête alors pendant le handshake TLS
côté voiture (aucune ligne « Côté voiture : TLS établi » dans le journal de l'app).

## La tâche

Remplacer, côté voiture uniquement, l'identité **md** publique par la **vraie identité CarService
extraite de l'app Android Auto installée sur le téléphone**. C'est l'approche qui fonctionne déjà,
sans problème, dans le dépôt privé **`ntserveruser/proxy_launcher`** du même compte. Reprends-la
**telle quelle, sans en modifier le fonctionnement**.

Classes à reprendre depuis `proxy_launcher`
(`app/src/main/java/com/example/protocol/`) :

- **`GearheadKeyExtractor.kt`** : port Kotlin pur de l'extracteur de clé privée RSA du CarService de
  Gearhead. Il lit l'APK installé de `com.google.android.projection.gearhead`
  (`ApplicationInfo.sourceDir` + `splitSourceDirs`, lisibles **sans root**), scanne les `classes*.dex`
  et en dérive `md_cert.pem` + `md_key.pem` (+ `gal_ca.pem`). Aucun binaire externe, pas de frida.
  Le chemin `copyViaRoot` (`su`) n'est qu'un repli : sur un téléphone non rooté, la lecture directe de
  `sourceDir` suffit.
- **`AaCertStore.kt`** : gère les fichiers de certificats (`certDir(context)` =
  `filesDir/aa_certs`), appelle `ensureGearheadIdentityExtracted(context)` qui écrit `md_cert.pem` et
  `md_key.pem` extraits, et permet aussi d'importer des PEM manuellement.

### Branchement attendu

1. Porter les deux fichiers Kotlin **sans changer leur logique** (seul le package peut être adapté ;
   leur unique dépendance externe est `com.example.diagnostics.LowLevelEventLogger` — soit fournir un
   équivalent minimal qui journalise via `com.aaproxy.ev.Journal.log(...)`, soit retirer ces appels de
   log, sans toucher à l'extraction). Ajouter le plugin Kotlin au build Gradle.
2. Dans `RelayService.keys(Context)` : appeler `AaCertStore.ensureGearheadIdentityExtracted(c)`. Si
   un `md_cert.pem` + `md_key.pem` a été extrait dans `filesDir/aa_certs`, **utiliser ces octets** pour
   l'identité md à la place des assets publics. **Laisser hu inchangé** (identité du serveur local).
   En cas d'échec d'extraction, **repli** sur les assets publics actuels (comportement d'aujourd'hui).
3. Même branchement dans l'aperçu : `PreviewActivity` passe par `RelayService.keys(...)`.
4. L'écran d'accueil (`MainActivity`) peut montrer l'état du certificat (public / extrait) et un bouton
   « réextraire ».

### À ne pas faire

- Ne pas modifier le fonctionnement de l'extracteur repris de `proxy_launcher`.
- Ne pas désactiver la vérification TLS du pair (déjà volontairement absente côté AA, voir
  `core/Tls.AcceptPeer`) ni toucher au relais protobuf.
- Ne pas changer le comportement sans certificat extrait : le repli public doit rester identique.

## Build et test

JDK 17+, SDK Android 35. Depuis la racine :

```sh
./gradlew testDebugUnitTest assembleDebug
```

Les tests du relais sont dans `app/src/test/java/com/aaproxy/ev/core/RelayTest.java`. Ajouter des
tests pour l'extraction (voir `GalTlsMitmSessionTest.kt` / `DhuReconnectionIntegrationTest.kt` de
`proxy_launcher` comme référence). L'APK de debug sort dans `app/build/outputs/apk/debug/`.

## Rappels dépôt

- Dépôt **privé** : `certs/` contient des clés privées, ne jamais le rendre public.
- Ne pas écrire d'identifiant de modèle (nom d'IA) dans les commits, le code ou les fichiers du dépôt.
