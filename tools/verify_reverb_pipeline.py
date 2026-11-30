# Python mirror of ReverbEngine.kt: runs the released Android .pte programs plus the exported
# decoder on a desktop CPU and transcribes the result with Whisper, to check the sampler end to end.
# Paths: hfc/reverb = a local snapshot of software-mansion/Reverb-TTS, exp/ = the exported decoder.
# Mirror of the Kotlin ReverbEngine: only the .pte programs, the tokenizer and the preset voice.
import sys, json, math, random, time, torch, numpy as np, soundfile as sf
import executorch.kernels.quantized
from executorch.runtime import Runtime
from tokenizers import Tokenizer
R="hfc/reverb"; MASK=1024
tok = Tokenizer.from_file(R+"/model/tokenizer.json")
v = json.load(open(R+"/voices/pl_male_standard.json"))
ref = torch.tensor(v["codes"]).view(8,-1)
text = sys.argv[1] if len(sys.argv)>1 else "Litwo, ojczyzno moja, ty jesteś jak zdrowie. Ile cię trzeba cenić, ten tylko się dowie, kto cię stracił."
def weight(s):
    import unicodedata
    w=0.0
    for ch in s:
        c=unicodedata.category(ch)[0]
        w+={'Z':0.2,'M':0.0,'P':0.5,'S':0.5,'N':3.5}.get(c,1.0)
    return w
def frames_for(t):
    f = weight(t)/(weight(v["transcript"])/v["speech_frames"])
    if f<50: f=50*(f/50)**(1/3)
    return max(1,int(f))
prompt = f"<|denoise|><|lang_start|>pl<|lang_end|><|instruct_start|>None<|instruct_end|><|text_start|>{v['transcript']} {text}<|text_end|>"
ids = torch.tensor(tok.encode(prompt, add_special_tokens=False).ids, dtype=torch.long)
F = frames_for(text); print("ids", len(ids), "frames", F)
prog = Runtime.get().load_program(R+"/model/executorch/xnnpack/int8a8/reverb_xnnpack_8da8w.pte")
pre, step, pol = [prog.load_method(n) for n in ("prefill","step","polish")]
dec = Runtime.get().load_program("exp/higgs_audio_2_decoder_xnnpack_fp32.pte").load_method("forward")
t0=time.time()
kv = pre.execute([ids, ref.long()])[0]
tokens = torch.full((8,F), MASK, dtype=torch.long)
steps=8; tshift=0.1
t=[i/steps for i in range(steps+1)]; t=[tshift*x/(1-(1-tshift)*x) for x in t]
rng = random.Random(0)
for s in range(steps):
    conf, best, held = step.execute([tokens, kv])
    conf=conf.numpy(); best=best.numpy(); held=held.numpy()
    tk=tokens[:2].numpy().copy()
    masked = tk==MASK; last = s==steps-1
    left=int(masked.sum()); quota=math.ceil(2*F*(t[s+1]-t[s]))
    k = left if last else min(left, quota)
    u = np.array([[rng.random() for _ in range(F)] for _ in range(2)])
    g = -np.log(-np.log(u+1e-10)+1e-10)
    score = (conf - 5.0*np.arange(2)[:,None])/5.0 + g
    score[~masked] = -np.inf
    flat = np.argsort(-score, axis=None)[:k]
    newtk = tk.copy()
    newtk.flat[flat] = best.flat[flat]
    if not last:
        revealed = ~masked
        cnt = min(round(0.25*k), int(revealed.sum()))
        h = held.copy(); h[~revealed]=np.inf
        doubt = np.argsort(h, axis=None)[:cnt]
        newtk.flat[doubt] = MASK
    tokens[:2] = torch.from_numpy(newtk)
fine = pol.execute([tokens, torch.tensor([ref.shape[1]]), kv])[0]
tokens[2:] = fine
gen=time.time()-t0
audio = dec.execute([tokens])[0].numpy()
audio = audio[: len(audio)-int(0.2*24000)]
print("gen s", gen, "audio s", len(audio)/24000)
sf.write("exp/pipeline.wav", audio, 24000)
from faster_whisper import WhisperModel
wm = WhisperModel("small", device="cpu", compute_type="int8")
segs,_ = wm.transcribe("exp/pipeline.wav", language="pl")
print("ASR:", " ".join(s.text for s in segs))
