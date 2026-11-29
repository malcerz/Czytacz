# Czytacz

Czytnik e-booków na Androida (EPUB, MOBI, AZW3, FB2, FB2.ZIP, TXT) z czytaniem na głos po polsku i podświetlaniem
czytanego słowa. Zachowanie wzorowane na AlReader: strony zamiast przewijania, strefy dotyku, motywy,
pasek stanu, zakładki, spis treści. Kod jest napisany od zera — z AlReadera nie skopiowano kodu ani zasobów.

Cel sprzętowy: Motorola Edge 50 Ultra (Snapdragon 8s Gen 3, Adreno 735), Android 9+ (arm64).

## Czytanie na głos

| Silnik | Głosy polskie | Warianty | Uwagi |
|---|---|---|---|
| **Systemowy TTS** | zależnie od silnika (Google: m.in. `pl-pl-x-bmg`, `pl-pl-x-jmk` – męskie) | – | podświetlanie słów z `onRangeStart` |
| **Supertonic 3** (sherpa-onnx) | 10 głosów | int8 | bardzo szybki, polecany do książek |
| **Piper** (sherpa-onnx) | darkman (M), męski WG (M), bass, mc_speech, jarvis, gosia (K), żeński WG (K), justyna (K) | int8 → fp16 → fp32 | najlżejszy |
| **Reverb** (ExecuTorch) | `pl_male_standard` (M) | int4 GPU (Vulkan) → int8 CPU (XNNPACK) | najwyższa jakość, ciężki, licencja wag CC BY-NC 4.0 |

Modele pobiera się w aplikacji (Głosy i czytanie). Reverb nie ma wersji fp16/fp32 na Androida — istnieją tylko
dla PyTorch i Apple MLX. Program QNN (NPU) wymaga bibliotek Qualcomm QAIRT, których nie można dołączyć, więc
używany jest GPU (Vulkan) albo CPU.

Dekoder kodeka Higgs Audio 2 (kody → dźwięk 24 kHz) nie jest częścią wydania Reverb na Androida; eksportuje go
`tools/export_reverb_decoder.py`, a aplikacja pobiera gotowy plik z gałęzi `models` tego repozytorium.
`tools/verify_reverb_pipeline.py` to kopia algorytmu z `ReverbEngine.kt` w Pythonie: uruchamia te same programy
`.pte` i sprawdza wynik rozpoznawaniem mowy (Whisper).

Podświetlanie słowa: systemowy TTS podaje granice słów sam; dla silników neuronowych czas każdego słowa jest
liczony z długości wypowiedzi (bez ciszy na brzegach) proporcjonalnie do długości słowa i pauz po
znakach interpunkcyjnych.

## Obsługa

- stuknięcie: strefy 3×3 (domyślnie lewo/góra = wstecz, prawo/dół = dalej, środek = menu), konfigurowalne,
- przesunięcie w bok: zmiana strony, przesunięcie przy lewej krawędzi: jasność,
- długie przytrzymanie słowa: czytaj na głos od tego miejsca,
- klawisze głośności: strony (gdy nic nie jest czytane),
- menu: spis treści, zakładki, start/stop czytania, głos, wygląd (6 motywów, 5 krojów, rozmiar, interlinia,
  marginesy, wcięcia, justowanie, dzielenie wyrazów), strefy dotyku,
- czytanie działa przy wygaszonym ekranie (usługa pierwszoplanowa z przyciskiem Zatrzymaj).

## Budowanie

```
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest
./gradlew assembleDebug -Pabis=arm64-v8a,x86_64   # także dla emulatora
```

GitHub Actions buduje APK przy każdym pushu i PR (artefakt `czytacz-debug-apk`).

## Licencje modeli

Piper: MIT (głosy WitoldG: MIT). Supertonic 3: OpenRAIL-M. Reverb: kod Apache-2.0, wagi CC BY-NC 4.0
(tylko użytek niekomercyjny). Dekoder Higgs Audio 2: Boson Higgs Audio 2 Community License — patrz `NOTICE`
i `licenses/`.
