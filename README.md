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
capteur « modèle d'énergie ». Réglages par défaut : Citroën ë-C4 2021.

## Mise en route

L'écran d'accueil de l'app guide l'installation, à faire une seule fois :

1. **Démarrage automatique** : activer le service d'accessibilité « Android Auto VE ». Il touche
   ⋮ → « Démarrer le serveur de l'unité principale » dans Android Auto, que Google réserve à son app.
   Si Android refuse : fiche de l'app → ⋮ → « Autoriser les paramètres restreints ».
2. **Mode développeur d'Android Auto** : toucher 10 fois « Version ».
3. **Dongle OBD** appairé en Bluetooth (facultatif). Sinon, saisir le niveau à la main : il est valable
   12 h et ne baisse pas pendant le trajet.
4. **Libérer la prise USB** : effacer « Ouvrir par défaut » d'Android Auto (et de Gearslip).

Ensuite, il suffit de brancher la voiture, téléphone déverrouillé. La première fois, choisir
**Android Auto VE → Toujours**.

Le serveur n'est démarré que s'il est arrêté, et redémarré s'il est figé. Sans le service
d'accessibilité, tout marche aussi en le démarrant à la main.

## Aperçu sans voiture

Le bouton **Aperçu sur le téléphone** affiche le vrai Android Auto à travers le même relais, comme si le
téléphone était l'écran de la voiture. Lancer un itinéraire dans Maps permet de vérifier l'effet du
profil VE. L'aperçu n'a pas de son, et ne teste ni l'USB ni l'écran de la voiture.

## Calcul de l'autonomie

Calibration reprise de `proxy_launcher`, modifiable dans l'app :

| Réglage | Défaut | Effet |
|---|---|---|
| Capacité utile à neuf | 40 kWh | multipliée par le SoH |
| SoH | 95 %, puis lecture OBD (`22D860`) mémorisée | capacité réelle |
| Consommation à 110 km/h | 185 Wh/km | 38 % roulement, 62 % air (S = 2,25 m², Cx ≈ 0,32) |
| Masse | 1560 kg | relief, accélérations |
| Température | capteur extérieur de la voiture, sinon batterie (`22D8EF`), sinon 20 °C | chauffage |

## Source du niveau de batterie

1. Dongle OBD (SPP Bluetooth classique, PID Stellantis `22D410`), si la mesure a moins de 10 min.
2. Niveau publié par la voiture elle-même, si elle en publie un.
3. Niveau saisi à la main.

Si rien n'est connu, rien n'est envoyé.

## Limites

- Câble USB uniquement, pas d'Android Auto sans fil.
- Les courbes de puissance et de charge viennent d'un modèle générique (Ford, tiré d'aa-proxy-rs). Tout
  le reste est celui de votre voiture (voir « Calcul de l'autonomie »).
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
