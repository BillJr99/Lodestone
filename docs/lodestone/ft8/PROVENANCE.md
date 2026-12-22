# FT8 and FT4 fixture provenance

The reference is ft8_lib by Kārlis Goba (YL3JG), MIT, at `9fec6ca39886edbf96f4f5e71edc76da5074e871`. The upstream files under `test/wav` and `test/wav/20m_busy` supply 69 FT8 recordings. Six are checked in with the reference output and the corresponding WSJT-X text. The full corpus is a separate acceptance run. Seven upstream WAVs use 6.4 kHz; reference parity uses their native rate. The app decodes resampled 12 kHz audio.

Build the goldens with `companion/app/src/test/resources/ft8/build_goldens.sh OUTPUT_DIRECTORY` in `gcc:13.3.0-bookworm@sha256:50e85821c43ea2fd683bf5ae41f5d6981c41bab0641e7640962759291ceb7f78`. The pinned build used GCC 13.3.0 and Python 3.11.2. The script enumerates the 69 upstream WAVs, compiles the C reference, exports the six checked-in captures, generates two synthetic FT4 fixtures, and records SHA-256 sums. The FFT license and original notices are in THIRD-PARTY-LICENSES.md.

Synthetic FT4 uses `gen_ft8 "CQ K1ABC FN42" ft4_a.wav 1500 -ft4` and `gen_ft8 "CQ K9ABC EN50" ft4_b.wav 900 -ft4`. The Python helper removes 0.73 s of leading builder silence, pads to a 7.5 s slot, and adds seeded noise. The C reference decodes these with `decode_ft8 -ft4`. The generator runs only in the offline fixture build.

| WAV | SHA-256 |
| --- | --- |
| `191111_110115.wav` | `aea482f19500a91cd85ef5441ae3b05dba949d7f51da4ed35efc1ccf3081f482` |
| `191111_110130.wav` | `f6bb1989793fd8f03e926845da7a91eb0ef43b75648f4362f9d0c24789285fd9` |
| `191111_110145.wav` | `c97d335bdc2b4ad8cca3f06a7cd8f923e62163cb2bc72499e2bee6a9ade1d312` |
| `ft4_a.wav` | `c1d9ff3e3b24cbd7a307200f60924835210b7b8dcc114eff80fa751062904b5d` |
| `ft4_b.wav` | `0ac13b2a44363fbcfbbf0c4eda011493233ed9e75ba6d0bd745a799af0d76f8b` |
| `test_01.wav` | `30071bb378b4f54e4ffdaf91920ed3074aa08afd2331ae918e636b5cec142776` |
| `test_02.wav` | `bfb0821c8b51ff93601273d5e4f9dd2310f25499b95ed8d4864a5219b65fb526` |
| `test_03.wav` | `f992c2e613fa264f1cebe96346c18cdf728fa9c30f5c2f8678f5692be85ef561` |

The fixture directory also contains the reference message files and their checksums.
