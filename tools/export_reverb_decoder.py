"""
Exports the Higgs Audio v2 codec decoder (codes [8, frames] -> 24 kHz audio) to an ExecuTorch
XNNPACK program, the piece Reverb's Android release leaves out.

    pip install torch executorch transformers huggingface_hub
    python tools/export_reverb_decoder.py higgs_audio_2_decoder_xnnpack_fp32.pte

The program is planned for up to 400 frames (16 s); the app keeps every utterance below that.
"""
import sys
import torch
from transformers import HiggsAudioV2TokenizerModel
from executorch.exir import to_edge_transform_and_lower
from executorch.backends.xnnpack.partition.xnnpack_partitioner import XnnpackPartitioner

CODEC, REVISION = "eustlb/higgs-audio-v2-tokenizer", "0e3a9177c2991016b8e5e17d23aa474ee665bef2"
MAX_FRAMES = 400


class Decoder(torch.nn.Module):
    def __init__(self, codec):
        super().__init__()
        self.codec = codec

    def forward(self, codes):  # [8, frames] int64
        return self.codec.decode(codes[None]).audio_values[0, 0]


def main(out: str) -> None:
    codec = HiggsAudioV2TokenizerModel.from_pretrained(CODEC, revision=REVISION).eval()
    example = torch.randint(0, 1024, (8, MAX_FRAMES))
    frames = torch.export.Dim("frames", min=2, max=MAX_FRAMES)
    program = torch.export.export(Decoder(codec).eval(), (example,), dynamic_shapes={"codes": {1: frames}}, strict=False)
    et = to_edge_transform_and_lower(program, partitioner=[XnnpackPartitioner()]).to_executorch()
    with open(out, "wb") as f:
        f.write(et.buffer)
    print(f"wrote {out}: {len(et.buffer)} bytes")


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "higgs_audio_2_decoder_xnnpack_fp32.pte")
