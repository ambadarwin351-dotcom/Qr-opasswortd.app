# dentsu-qr

QR code Wi-Fi en un toucher. **APK Android** + web (Vercel).

- **Dans l’APK** : l’app lit le nom du Wi-Fi connecté et l’affiche ; on touche le réseau, on entre le mot de passe (une seule fois, mémorisé sur le téléphone) et le QR apparaît avec le mot de passe en clair, prêt à enregistrer ou partager.
- **Sur le web** : même écran, avec saisie manuelle du réseau et du mot de passe.
- Format QR standard : `WIFI:T:WPA;S:<réseau>;P:<mot de passe>;H:false;;`.

## Limite Android à connaître

Depuis Android 10, une app ne peut pas lire le mot de passe Wi-Fi enregistré (sauf téléphone rooté : l’app tente alors une lecture automatique). Le nom du réseau, lui, est détecté automatiquement (permission localisation + GPS activés, exigés par Android).

## Structure

- `www/` : app web (HTML/CSS/JS, lib QR locale dans `vendor/qrcode.js`) — source de l’APK et de la page Vercel.
- `public/` : dossier publié par Vercel (copie de `www/` + `dentsu-qr.apk`).
- `releases/dentsu-qr.apk` : APK release signé.
- `android/` : projet Capacitor 6 (plugin natif `WifiQrPlugin.java` : Wi-Fi connecté, mot de passe si root, enregistrement de l’image).
- `scripts/make-icons.py`, `sync-public.sh`, `build-apk.sh`.

## Commandes

```bash
bash scripts/build-apk.sh     # compile l'APK release et met à jour public/
bash scripts/sync-public.sh   # recopie www/ (+ APK) dans public/
python3 scripts/make-icons.py # régénère les icônes
```

L’APK est signé avec `android/keystore/dentsu-qr.jks` (hors dépôt, conservé dans le workspace) : garder ce fichier pour que les mises à jour s’installent par-dessus l’existant.

Dev : NatsuTech’s / Alva’sDev 🇨🇬
