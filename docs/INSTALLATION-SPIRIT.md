# Installer et tester Spirit Horizon

1. Vérifie la projection et le tactile à l’arrêt avec la documentation du [projet AARE](https://github.com/prototux/AARE).
2. Compile Spirit selon le README, puis installe l’APK de test sur ton téléphone Android.
3. Depuis AARE Spirit, configure les autorisations requises pour les fonctions choisies. Connecte ensuite le téléphone au système embarqué et ouvre Spirit Horizon.
4. Vérifie à l’arrêt l’affichage du tableau de bord, la position GPS, le tactile et la sortie audio. Teste ensuite la navigation et la lecture d’un vocal depuis l’écran.
5. Pour signaler un problème, indique le modèle du téléphone, sa version Android, le véhicule, le système embarqué et les étapes pour reproduire le problème. Retire les adresses et identifiants des extraits de journal.

## Audio sur le SYNC

La configuration testée sur la Mach‑E et le Galaxy S23 Ultra utilisait le fork de Shizuku maintenu par thedjchi, installé séparément. Démarre Shizuku, puis sélectionne la méthode Shizuku dans les réglages Audio voiture d’AARE Spirit et accorde l’autorisation quand le téléphone la demande. Les besoins de configuration varient selon le système embarqué. La version exacte utilisée reste à confirmer. [Versions du fork Shizuku](https://github.com/thedjchi/Shizuku/releases)

## Services facultatifs

Place tes propres clés dans ton fichier local `~/.gradle/gradle.properties`. Laisse-les vides pour compiler sans ces services.

```properties
tomtomKey=
hereKey=
```

TomTom sert à la planification des recharges et aux fonctions de trafic. HERE fournit les estimations de péage. Les clés définies à la compilation sont intégrées à l’APK. Garde les APK contenant tes clés pour tes essais personnels. Pour partager un APK, compile-le avec les deux valeurs vides.
