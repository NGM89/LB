# CameraTranslate

App Android nativa (Kotlin) che inquadra un testo con la fotocamera, lo riconosce, lo traduce e
disegna la traduzione **sopra** il testo originale, in tempo reale. Tutto avviene sul dispositivo:
nessuna chiave API, nessun server. È il punto di partenza per la versione iOS in Swift (vedi in fondo).

## Come funziona

```
CameraX (Preview + ImageAnalysis)
        │  frame RGBA già ruotato, max ~3 al secondo
        ▼
TextAnalyzer ── ML Kit Text Recognition ──▶ blocchi di testo + rettangoli (coordinate del buffer)
        │
        ▼
MainActivity.onFrame
   ├─ buffer → sensore → schermo  (inversa di sensorToBufferTransformMatrix × sensorToViewTransform)
   ├─ TranslationEngine.detectLanguage   (se la lingua sorgente è "Rileva lingua")
   ├─ TranslationEngine.cached / translate  (ML Kit Translation, cache LRU, modelli scaricati on demand)
   └─ OverlayMapper.toItem  (centro, lati, inclinazione, colore di sfondo campionato dal frame)
        │
        ▼
OverlayView   rettangolo del colore dello sfondo + testo tradotto adattato al box
```

File principali:

| File | Ruolo |
| --- | --- |
| `app/src/main/java/com/lb/cameratranslate/MainActivity.kt` | Avvio fotocamera, orchestrazione della pipeline, fermo immagine, selettori lingua |
| `camera/TextAnalyzer.kt` | Analyzer CameraX: throttling dei frame e OCR con ML Kit |
| `camera/FrameResult.kt` | Risultato di un frame: bitmap, matrice sensore→buffer, blocchi riconosciuti |
| `translate/TranslationEngine.kt` | Traduzione on-device con cache, download modelli, identificazione lingua |
| `translate/Languages.kt` | Lingue proposte nei selettori |
| `overlay/OverlayMapper.kt` | Proiezione dei blocchi sullo schermo e scelta dei colori |
| `overlay/OverlayView.kt` | Disegno dell'overlay con adattamento del font al box |

Scelte da conoscere:

- **Coordinate.** `ImageAnalysis` è configurato con `setOutputImageRotationEnabled(true)` e formato RGBA,
  quindi il bitmap è già verticale e i rettangoli dell'OCR sono in pixel del bitmap. La proiezione sullo
  schermo usa le matrici fornite da CameraX e PreviewView, così rotazione, scala e crop dell'anteprima
  sono sempre coerenti anche se preview e analisi hanno aspect ratio diversi.
- **Stabilità.** OCR al massimo ogni 350 ms, cache delle traduzioni per stringa, interpolazione della
  posizione dei box fra un frame e l'altro, e l'overlay resta visibile per 700 ms se un frame non trova testo.
- **Fermo immagine.** Il pulsante "Blocca" mostra l'ultimo frame analizzato con la stessa matrice
  dell'overlay, quindi l'allineamento è esatto e le traduzioni ancora in corso compaiono appena pronte.
- **Colori.** Lo sfondo di ogni box è la media dei pixel lungo il perimetro del rettangolo (quasi solo sfondo,
  pochissimo inchiostro); il testo è bianco o nero in base alla luminanza.
- **OCR.** Il riconoscitore è quello per alfabeto latino. Per cinese, giapponese, coreano o devanagari ML Kit
  offre riconoscitori separati da aggiungere come dipendenze.

## Compilare ed eseguire

Requisiti: Android Studio (Ladybug o più recente) oppure JDK 17+ con l'SDK Android (platform 35, build-tools 35),
e un telefono fisico con Android 8.0+ (l'emulatore non ha una fotocamera utile).

```bash
export ANDROID_HOME=/percorso/android-sdk     # oppure crea local.properties con sdk.dir=...
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Al primo avvio concedi il permesso fotocamera. La prima volta che usi una coppia di lingue l'app scarica
il modello di traduzione (circa 30 MB, serve la rete una sola volta).

L'APK di debug è grande (oltre 100 MB) perché include i modelli OCR di ML Kit e non è minimizzato; una build
release con R8 e App Bundle lo riduce molto.

## Prossimi passi

1. Provare sul telefono e tarare `minIntervalMs`, la risoluzione di analisi e lo smoothing.
2. Decidere la granularità dell'overlay: oggi si traduce per **blocco** (paragrafo); per cartelli e menu
   può funzionare meglio per **riga** (`block.lines`), al prezzo di perdere contesto nella traduzione.
3. Mantenere l'overlay anche quando un blocco sparisce per un frame, con tracking più robusto dei box.
4. Aggiungere pinch-to-zoom e tap-to-focus (CameraX li supporta in poche righe con `CameraController`).
5. Build release firmata, R8 attivo e App Bundle per ridurre le dimensioni.

## Mappa per la versione iOS (Swift)

L'architettura si trasferisce uno a uno; cambiano solo i framework.

| Android (questo progetto) | iOS |
| --- | --- |
| CameraX `Preview` + `ImageAnalysis` | `AVCaptureSession` + `AVCaptureVideoDataOutput` (delegate `captureOutput(_:didOutput:from:)`) |
| ML Kit Text Recognition | Vision `VNRecognizeTextRequest` (livello `.accurate`, `usesLanguageCorrection`) |
| ML Kit Language Identification | `NLLanguageRecognizer` (Natural Language) |
| ML Kit Translation | Framework `Translation` (iOS 17.4+, `TranslationSession`) oppure ML Kit per iOS via CocoaPods |
| `sensorToBuffer` × `sensorToView` | `AVCaptureVideoPreviewLayer.layerRectConverted(fromMetadataOutputRect:)` sulle `boundingBox` normalizzate di Vision |
| `OverlayView` (Canvas, StaticLayout) | `UIView` custom con `draw(_:)` e `NSAttributedString`, oppure `CATextLayer` per blocco |
| `TranslationEngine` con `LruCache` + coroutine | `actor` Swift con `NSCache` + `async/await` |
| Fermo immagine con `ImageView` + matrice | `UIImageView` con l'ultima `CVPixelBuffer` convertita in `UIImage` |

Attenzione: Vision restituisce le bounding box normalizzate (0…1) con origine in basso a sinistra, quindi
l'asse Y va invertito prima di convertire in coordinate del layer.
