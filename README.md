# Bocapatch

App Android qui remet des projecteurs Ayrton sur des réglages connus par simple scan NFC,
machine éteinte ou allumée. Elle reproduit ce qu'écrit l'app officielle Ayrton Mobile Manager.

## Utilisation

1. Choisir un dataset : **Art-Net**, **DMX filaire** ou **WDMX sans fil**.
2. Scanner les machines à la chaîne.
   - Fond **vert** + id : écrit et relu à l'identique.
   - Fond **bleu** + id : la machine avait déjà les bons réglages, rien n'est écrit.
   - Fond **rouge** : échec d'écriture ou relecture différente. Rescanner.
   - Tag retrouvé vide (écriture interrompue) : l'app le reconstruit à partir de la dernière
     sauvegarde de cette machine et y applique le dataset. Si la machine n'a jamais été scannée,
     l'allumer pour qu'elle réécrive son tag.
   - UID inconnu : l'app demande « mon id » (101-120 spots, 201-216 washes), l'enregistre,
     puis il faut rescanner la machine pour écrire.
3. **Tables** : pour chaque dataset, une ligne par id (univers, adresse, mode).
   Sans ligne, seul le signal est changé ; adresse, univers et mode restent ceux de la machine.
4. **Réglage manuel** : un scan lit la machine, on modifie, « Écrire au prochain scan », on rescanne.
5. **Exporter / Importer** : tout tient dans un JSON éditable sur PC.

```json
{
  "machines": { "4179:0001E2B5": 101 },
  "datasets": {
    "ARTNET": { "101": { "universe": 0, "address": 1, "mode": 1 } },
    "DMX": {},
    "WDMX": {}
  }
}
```

`mode` est un index : Stradale Profile 0 = Extended (65), 1 = Standard (42) ;
Nando 502 Wash 0 = Standard, 1 = Basic, 2 = Extend Ring, 3 = Extend Pixel.

## Compiler

Chaque push sur `main` compile l'APK via GitHub Actions : l'APK est publié dans la release `latest` (fichier `bocapatch.apk`).
En local : ouvrir le dossier dans Android Studio (Koala ou plus récent).
Si Android Studio réclame le wrapper Gradle, le laisser le régénérer (Gradle 8.7).
Tests du codec : `./gradlew test`.

## Format du tag

Enregistrement NDEF MIME `application/octet-stream`. Détail des champs dans `Codec.kt`.
Le CRC est un CRC-32/MPEG-2 sur le payload à partir de l'octet 5, stocké en little-endian aux octets 1-4.

| Modèle | Zone écrite | Adresse / univers / signal | Mode |
|---|---|---|---|
| Stradale Profile | 156 octets | 109 / 111 / 113 | 114 |
| Nando 502 Wash | 158 octets | 109 / 111 / 113 | 126 |

Signal : 0 DMX, 1 WDMX, 2 Art-Net, 3 sACN.

## Limites connues

- Nando 502 Wash : les adresses secondaires « Effect » et « Pwr led pix » ne sont pas touchées
  (elles suivent l'adresse principale quand « Follow Main » est sur On, réglage d'usine).
- Les réglages IP ne sont pas modifiés par les datasets.
- Tout modèle autre que ces deux-là est refusé à la lecture.
