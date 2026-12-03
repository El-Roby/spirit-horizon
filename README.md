# Spirit Horizon

[English](README.en.md)

Tableau de bord expérimental pour le SYNC de la Mustang Mach‑E, dérivé d’[AARE](https://github.com/prototux/AARE). Il réunit la navigation, la recharge, l’état de la batterie, la météo et la musique. Le projet est indépendant de Ford, Google, Apple et de l’équipe AARE.

Les essais ont été réalisés sur une Mustang Mach‑E avec SYNC et un Samsung Galaxy S23 Ultra. La compatibilité et le routage audio peuvent varier selon le téléphone et le système embarqué. Cette variante est destinée à Android.

## Aperçus

| Tableau de bord | Trajet longue distance |
| --- | --- |
| ![Tableau de bord sur le SYNC](docs/screenshots/dashboard-sync.jpg) | ![Trajet européen et étapes de recharge](docs/screenshots/trajet-europe.jpg) |

| Guidage 3D | Recharge à proximité |
| --- | --- |
| ![Guidage 3D sur le SYNC](docs/screenshots/guidage-sync.jpg) | ![Bornes proches sur le SYNC](docs/screenshots/bornes-sync.jpg) |

## Compiler

Installe le SDK Android et un JDK 17 à 21, puis renseigne le chemin du SDK dans Android Studio ou via `ANDROID_HOME`. Les fichiers web embarqués sont dans `spirit-web/public`.

```sh
./build.sh :app:assembleDebug
node --test spirit-web/tests/*.test.mjs
```

L’APK de test est généré dans `app/build/outputs/apk/debug/`. Le build utilise la signature de débogage locale.

TomTom et HERE sont facultatifs. Pour les activer, utilise tes propres clés dans la configuration Gradle locale. Voir le [guide d’installation et de test](docs/INSTALLATION-SPIRIT.md).

## Crédits et licence

La base de projection vient du projet [AARE de prototux](https://github.com/prototux/AARE). Voir le [README d’origine](docs/AARE-UPSTREAM.md) et la [licence GPL‑3.0](LICENSE). Spirit Horizon ajoute le tableau de bord, les intégrations de planification et les adaptations testées sur la Mach‑E. Le développement a été réalisé avec l’aide de l’IA, puis testé sur le matériel indiqué.
