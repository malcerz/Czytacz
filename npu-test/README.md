# Reverb na NPU – aplikacja testowa

Osobna, minimalna aplikacja (`:npu-test`), która uruchamia Reverb TTS z siecią główną na NPU
Hexagon (Qualcomm QNN/HTP) i wypowiada jedno zdanie testowe. Nie zmienia aplikacji Czytacz.

## Dwa APK, dwa środowiska ExecuTorch

| APK | Nazwa w telefonie | Biblioteki |
|---|---|---|
| `et`  | Reverb NPU (ET)  | `org.pytorch:executorch-android-qnn:1.5.1` z Maven Central |
| `rne` | Reverb NPU (RNE) | prekompilowane ExecuTorch z `react-native-executorch` 0.11.1 (to, z czym Software Mansion publikuje programy QNN) |

Oba używają `com.qualcomm.qti:qnn-runtime:2.47.0`, bo programy Reverb QNN zbudowano QAIRT 2.47.0
(widać to w pliku `.pte`). Można je zainstalować obok siebie. Jeśli jeden nie ruszy, warto spróbować drugiego.

## Pliki modelu

Folder: `Download/CzytaczNPU/` (po nadaniu dostępu do plików), w przeciwnym razie folder aplikacji
pokazany na ekranie. Przycisk „Wybierz pliki modelu…” kopiuje wybrane pliki do tego folderu.

| Plik | Skąd |
|---|---|
| `reverb_qnn_int4_v73.pte` | https://huggingface.co/software-mansion/Reverb-TTS/resolve/v1.0.0/model/executorch/qnn/int4/reverb_qnn_int4_v73.pte |
| `higgs_audio_2_decoder_xnnpack_fp32.pte` | https://github.com/malcerz/czytacz/raw/models/higgs_audio_2_decoder_xnnpack_fp32.pte |
| `tokenizer.json` | https://huggingface.co/software-mansion/Reverb-TTS/resolve/v1.0.0/model/tokenizer.json |
| `pl_male_standard.json` | https://huggingface.co/software-mansion/Reverb-TTS/resolve/v1.0.0/voices/pl_male_standard.json |

## Dlaczego v73 i czy trzeba konwertować

Software Mansion publikuje gotowe programy QNN dla Hexagon v69, v73, v75, v79 i v81. Snapdragon 8s Gen 3
(SM8635) ma HTP **V73**, ten sam co 8 Gen 2 (SM8550). Program `v73` został skompilowany z `soc_type=SM8550`
i 8 MB VTCM, a według tabeli SoC w ExecuTorch (`backends/qualcomm/serialization/qc_schema.py`) SM8635 ma
**4 MB VTCM**. To najbliższe gotowe dopasowanie, ale może nie wczytać się z powodu braku pamięci VTCM
(błąd przy `loadMethod`, aplikacja pokaże etap). Wtedy potrzebna jest kompilacja pod SM8635, opisana niżej.

Sprawdzony interfejs programu (odczytany z pliku, zgodny z `reverbBackbone.ts` w react-native-executorch):

- `prefill(text i32[1024], reference i32[8,1024], lengths i32[2]) -> 48 × f16[6,1024,128]`
  (tekst w slotach 0–511, ramki głosu od slotu 512),
- `step` / `step_t256` / `step_t128` (512 / 256 / 128 ramek): `(tokens i32[8,T], 48 × cache, lengths i32[4], prior f16[T,4,1024])`
  `-> (confidence, prediction, held, codebooks 2–7, logits 4–7)`; polish to dwa wywołania `step` z `lengths[3] = ramki głosu`.

### Gdyby trzeba było skompilować program dokładnie pod SM8635

Wymaga to QAIRT SDK 2.47 (pobranie z Qualcomm Software Center, wymaga konta) i kodu eksportu Reverb do QNN,
którego Software Mansion nie opublikowało. Ścieżka w ExecuTorch wygląda tak:

```python
from executorch.backends.qualcomm.utils.utils import generate_qnn_executorch_compiler_spec, generate_htp_compiler_spec, to_edge_transform_and_lower_to_qnn
from executorch.backends.qualcomm.serialization.qc_schema import QcomChipset
backend = generate_htp_compiler_spec(use_fp16=False)
spec = generate_qnn_executorch_compiler_spec(soc_model=QcomChipset.SM8635, backend_options=backend)
# model: statyczne prefill/step jak wyżej, kwantyzacja int4 wag (16a4w) przez QnnQuantizer
```

`QcomChipset.SM8635` istnieje w ExecuTorch (V73, 4 MB VTCM). Najpierw warto sprawdzić gotowy `v73`: jeśli się wczyta, konwersja jest zbędna.

## Budowa

```
pip install patchelf          # tylko wariant rne
./gradlew :npu-test:assembleEtRelease :npu-test:assembleRneRelease
```

Wariant `rne` dopisuje do `libexecutorch.so` zależność od bibliotek backendów QNN i XNNPACK (patchelf),
żeby ich rejestracja trafiła do rejestru środowiska Java. Tak samo jest zbudowany AAR z Maven.

## Licencje

Wagi Reverb: CC BY-NC (Software Mansion). Dekoder Higgs Audio 2: licencja Boson AI, patrz `NOTICE`.
