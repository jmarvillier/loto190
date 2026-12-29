# Loto 1–90

Tirage manuel ou automatique des 90 numéros, avec annonce vocale en français.

- `index.html` : toute l'interface, commune au site web et à l'appli Android.
- `android/` : l'appli Android (Capacitor). `LotoPlugin.java` gère les appels, l'écran allumé et la voix.
- `www/` est généré à partir de `index.html` ; ne pas le modifier à la main.

## Compiler l'APK

Il faut Node 22+, Java 21 et le SDK Android 36 (`ANDROID_HOME`).

```bash
npm ci
npm run apk
```

Résultat : `android/app/build/outputs/apk/release/app-release.apk`.

Pour le publier, le copier à la racine sous le nom `loto190.apk` : c'est le fichier du bouton de téléchargement du site.

À chaque nouvelle version, augmenter `versionCode` et `versionName` dans `android/app/build.gradle`.

## Signature

La clé n'est **pas** dans le dépôt. Placer `loto190.keystore` et `keystore.properties` dans `android/`.
Sans la même clé, Android refuse d'installer une mise à jour par-dessus l'appli existante.
