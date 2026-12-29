# Blocco note offline

Blocco note Android leggero, privato e completamente offline.
Versione **1.2.2**.

- Nessun permesso richiesto, in particolare niente Internet
- Nessun account, cloud, pubblicità o tracker
- Note e copie delle immagini conservate solo nella memoria privata dell'app
- Salvataggio automatico, ricerca, massimo 3 note fissate, 4 colori
- Immagini nelle note, tema chiaro/scuro
- Protezione facoltativa per singola nota con PIN unico
- Esportazione in testo e PDF, condivisione come testo
- Backup e ripristino completi in un unico file ZIP scelto dall'utente;
  le note protette sono cifrate nel backup

Requisiti: Android 8.0 o successivo. Package: `it.michele.blocconote`.

## Compilazione

Il progetto è Java nativo senza librerie esterne e senza Gradle.
Servono un JDK e l'Android SDK con platform 36 e build-tools 36.0.0.
Imposta `JAVA_HOME`, `ANDROID_SDK_ROOT` e le variabili di firma
`KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`,
poi esegui `./build.sh`. La chiave di firma non è inclusa nel repository.

## Licenza

Codice proprietario: vedi [LICENSE](LICENSE). Tutti i diritti riservati;
nessuna licenza di copia, modifica o redistribuzione senza permesso
scritto del titolare.

Copyright © 2026 Michele De Matteis.
