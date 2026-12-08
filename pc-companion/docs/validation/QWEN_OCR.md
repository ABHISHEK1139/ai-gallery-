# Qwen-only caption and text extraction comparison

Measured on 2026-12-07. Qwen3.5 2B with thinking off produced the best overall
reference-text score. Qwen3.5 0.8B with thinking off was fastest. Thinking was
costly and reduced the overall delivered text score because it sometimes used
the entire generation budget before producing a complete answer.

This experiment adds a benchmark and report. It does not remove PaddleOCR,
change the running pipeline configuration, or establish parity with PaddleOCR.

## Four configurations

Each row is 18 images processed twice (36 requests). Total time includes failed
requests and excludes the separately measured initial model warmup.

| Model | Thinking | Complete JSON responses | Total for 36 requests | Mean per image | Word precision | Word recall | Word F1 | Character error rate |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| Qwen3.5 0.8B | Off | 36/36 | 68.52 s | 1.90 s | 89.2% | 77.0% | 82.7% | 25.0% |
| Qwen3.5 0.8B | On | 32/36 | 295.42 s | 8.21 s | 87.3% | 73.9% | 80.0% | 33.1% |
| Qwen3.5 2B | Off | 36/36 | 239.38 s | 6.65 s | 90.5% | 91.0% | 90.8% | 14.5% |
| Qwen3.5 2B | On | 27/36 | 1,657.00 s | 46.03 s | 91.8% | 59.4% | 72.1% | 43.8% |

Word F1 balances recovered reference words against extra output words; it is
not a percentage of images transcribed correctly. Character error rate (CER)
is lower when better. Both scores use only the transcription field. Caption
quality is not scored. The micro averages weight images with more reference
text more heavily. Equal-image mean word F1 was 77.7%, 74.0%, 85.7%, and 63.7%
respectively, in the same row order.

2B/off improved word F1 by 8.1 percentage points over 0.8B/off, while taking
3.49 times as long. 0.8B/off delivered 42.81 matched reference words per second
and 2B/off delivered 14.38. These are throughput measurements, not power or
energy efficiency measurements.

Thinking increased average time 4.31 times for 0.8B and 6.92 times for 2B.
All 13 incomplete requests hit the 4,096-token generation limit. There were no
reported HTTP errors. Thinking text was observed in every thinking-on request
and in no thinking-off request; reasoning content was discarded immediately.
These findings apply to this finite budget, prompt, runtime, and hardware.

## Results by image type

| Image type | Unique images | 0.8B/off F1 | 0.8B/on F1 | 2B/off F1 | 2B/on F1 | 0.8B/off mean | 2B/off mean |
|---|---:|---:|---:|---:|---:|---:|---:|
| English receipts | 4 | 92.5% | 91.5% | 95.1% | 46.0% | 2.84 s | 8.99 s |
| English scanned forms | 4 | 92.8% | 94.1% | 96.0% | 96.3% | 2.88 s | 9.73 s |
| Scene word crops | 4 | 100% | 93.3% | 100% | 100% | 0.49 s | 0.89 s |
| Hindi/Sanskrit book pages | 2 | 54.6% | 38.6% | 83.2% | 45.5% | 3.51 s | 17.59 s |
| Low-resolution Hindi headlines | 2 | 17.4% | 12.2% | 21.4% | 6.3% | 0.79 s | 2.04 s |
| No visible text controls | 2 | 4/4 empty | 4/4 empty | 4/4 empty | 4/4 empty | 0.41 s | 1.00 s |

The control counts include both passes. Scene word crops are simple isolated
words and do not establish accuracy on full street scenes. Hindi pages contain
both Hindi commentary and Sanskrit verses.

Individual answer review found material limitations:

- 0.8B/off described a Hindi page containing text but returned an empty
  transcription with `text_status: none`, identically on both passes.
- Both models made major word substitutions on the 318-by-59-pixel Hindi
  headlines. 2B/off also invented a caption about a person standing in front
  of a building for one text-only image. A larger model does not eliminate
  hallucinations.
- The Hindi mirror references include annotation defects and reading-order
  artifacts, so their numerical scores are approximate. Visual review still
  confirms large transcription failures on the headline samples.
- Thinking on slightly improved the form score but increased 2B form time
  from 9.73 to 48.65 seconds per image. It offered no useful overall tradeoff
  for this test.

## Method and hardware

- Windows, NVIDIA GeForce RTX 3050 Laptop GPU, 4,096 MiB VRAM; driver 621.47.
- Ollama-compatible local runtime reports version 0.40.21; both installed tags
  report Q8_0 quantization. Exact model digests and residency responses are
  recorded in the evidence. Runtime residency does not indicate identical
  GPU placement: at warmup it reported approximately 0.61 GB total/VRAM for
  0.8B and 3.03 GB total/1.90 GB VRAM for 2B. Timing therefore measures these
  actual installed configurations, including runtime placement decisions.
- Same joint caption/transcription prompt and JSON schema for all requests.
  Reference text is never provided to the model. Temperature 0, seed 42,
  8,192 context tokens, 4,096 maximum generated tokens including thinking.
- Input images retain aspect ratio with a 1,536-pixel maximum side, without
  upscaling. All downloaded samples are already below that limit. Production
  captions currently use a 768-pixel cap; this test evaluates larger inputs
  for reading text. The runtime may perform further internal preprocessing.
- Serial requests, model grouped, two passes. Off/on order alternates per
  image and reverses on pass two. Model order remains 0.8B then 2B. Runtime
  caching is enabled; these are warm service measurements, not fresh-process
  latency or a thermally controlled laboratory test.
- 0.8B/off took 38.24 and 30.28 seconds per 18-image pass. 2B/off took 118.70
  and 120.68 seconds. Their transcriptions and scores were identical between
  passes; thinking-on runs showed some output variation despite a fixed seed.
- Initial warmup requests took 10.40 seconds (0.8B) and 9.59 seconds (2B),
  including inference. Reported model-load portions were 9.21 and 8.00 seconds.
- Total measured request time was 37 minutes 40 seconds, plus approximately
  20 seconds for warmups and minor benchmark/report overhead.

CER uses NFC normalization, case folding, and collapsed whitespace. Word
scores use Unicode letters/numbers/combining marks with punctuation ignored,
and multiset matching to tolerate differing reading order while penalizing
missing, substituted, and repeated words. Failures remain in timing and score
denominators; unparseable answers score as empty text. Controls are excluded
from text accuracy and checked separately. Full-image spatial word order is
approximated from dataset boxes; CER can penalize valid alternate reading
orders. Exact whole-image matches occurred only on the four scene words.

## Sources and evidence

Selection was the first N rows from each source, before seeing model outputs.
Dataset revisions and image hashes are saved in the manifest.

- Receipts: [ICDAR2019-SROIE](https://huggingface.co/datasets/jsdnrs/ICDAR2019-SROIE), first four test rows, official word annotations.
- Forms: [FUNSD](https://huggingface.co/datasets/nielsr/funsd), first four test rows, official word annotations.
- Scene words: [IIIT5K mirror](https://huggingface.co/datasets/Berzerker/iiit5k_ocr_dataset), first four train rows.
- Book pages: [Hindi OCR mirror](https://huggingface.co/datasets/damerajee/hindi-ocr), first two train rows.
- Headlines: [Hindi OCR clean RL mirror](https://huggingface.co/datasets/UlrickBL/hindi_ocr_clean_rl), first two train rows.
- Empty controls: imageio's public `chelsea.png` and `coffee.png`, pinned to
  imageio-binaries commit `f8f64710ea88e7e4a352c0f7d8c0deac9f5fd685`.

Local evidence: `test_artifacts/qwen-ocr/run-20261207-155312/`. It contains the
HTML/Markdown reports, metadata, raw final answers, per-request scores and
timing counters. Source images and reference transcriptions are retained in
`test_artifacts/qwen-ocr/corpus/`. No private reasoning is retained.

Reproduce with:

```powershell
.\.venv\Scripts\python.exe -m scripts.benchmark_qwen_ocr
```

The script verifies prepared-image hashes when reusing the corpus and refuses
downloaded dataset rows from a different revision. Downloaded assets and
individual evidence remain ignored by Git.

## Recommendation

Use thinking off for any Qwen text extraction deployment based on these data.
2B/off is the better Qwen-only candidate when recovered text matters; 0.8B/off
is the throughput choice when more omissions are acceptable. Neither provides
reliable low-resolution Hindi transcription in this sample.

Do not remove the dedicated OCR implementation based solely on this four-way
test. PaddleOCR was not timed or scored on these same images, and no caption,
video, bounding-box, or end-to-end pipeline comparison was performed. A direct
same-image PaddleOCR baseline would resolve whether Qwen-only is an acceptable
replacement for the gallery's text-search requirements.
