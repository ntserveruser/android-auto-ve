# Android Auto VE

Une seule app, sur **un téléphone Android non rooté** : elle fait croire à Android Auto que la voiture
est un véhicule électrique et lui transmet le niveau de batterie, pour les itinéraires VE de Google Maps.
Ni tablette, ni app compagnon, ni launcher.

```
Voiture (câble USB) ⇄ Android Auto VE ⇄ Android Auto du téléphone (127.0.0.1:5277)
                            ▲
              dongle OBD Bluetooth (ou niveau saisi à la main)
```

Tout passe tel quel, sauf la description de la voiture : type électrique, prises Type 2 et CCS,
capteur « modèle d'énergie ». Réglages par défaut : Citroën ë-C4 50 kWh (46,3 kWh utiles).

## Mise en route

Une seule fois :

1. Android Auto → toucher 10 fois **Version** pour activer le mode développeur.
2. Réglages Android → Applications → Android Auto → **Ouvrir par défaut** → effacer les préférences.
   Faire de même pour Gearslip s'il est installé.
3. Appairer le dongle OBD en Bluetooth, le choisir dans l'app, puis **Tester le dongle OBD**.
   Sans dongle, saisir le niveau à la main (valable 12 h, il ne baisse pas pendant le trajet).

Après chaque redémarrage du téléphone : Android Auto → ⋮ → **Démarrer le serveur unité principale**.
Ce service n'est pas accessible aux autres apps : sans root, ce geste ne peut pas être automatisé.

Dans la voiture : brancher le câble et choisir **Android Auto VE → Toujours**.

## Aperçu sans voiture

Le bouton **Aperçu sur le téléphone** affiche le vrai Android Auto à travers le même relais, comme si le
téléphone était l'écran de la voiture. Lancer un itinéraire dans Maps permet de vérifier l'effet du
profil VE. L'aperçu n'a pas de son, et ne teste ni l'USB ni l'écran de la voiture.

## Source du niveau de batterie

1. Dongle OBD (SPP Bluetooth classique, PID Stellantis `22D410`), si la mesure a moins de 10 min.
2. Niveau publié par la voiture elle-même, si elle en publie un.
3. Niveau saisi à la main.

Si rien n'est connu, rien n'est envoyé.

## Limites

- Câble USB uniquement, pas d'Android Auto sans fil.
- La courbe de consommation est celle d'un modèle générique (Ford, tiré d'aa-proxy-rs) : seuls le niveau
  et la capacité sont ceux de votre voiture.
- Certaines voitures d'après 2020 refusent le certificat public utilisé ici. La session s'arrête alors
  pendant le TLS côté voiture : remplacer `certs/md_cert.pem` et `certs/md_key.pem`, puis recompiler.
- En cas de problème : **Copier le journal** dans l'app.

## Compiler

JDK 17+ et SDK Android 35 :

```sh
./gradlew testDebugUnitTest assembleDebug
```

L'APK est dans `app/build/outputs/apk/debug/`. `certs/` contient des clés privées : garder le dépôt privé.

`ev_model.bin` et la logique VE viennent de [aa-proxy-rs](https://github.com/aa-proxy/aa-proxy-rs) (GPL-2.0).
