# ADR-073 V1 drill

| Window | Minutes | Blocks | Blocks/min | Messages | Proposers | Heights with a view > 0 |
|---|---:|---:|---:|---:|---|---:|
| healthy, F up | 10.0 | 560 | 56.1 | 2506 | 8a88e3dd:560 | 0 |
| F down, before the lagging restart | 29.0 | 1626 | 56.0 | 5663 | ca93ac17:1626 | 2 |
| F down, lagging member stopped and back | 5.0 | 240 | 47.8 | 947 | ca93ac17:240 | 1 |
| F down, after the lagging restart | 30.2 | 1732 | 57.4 | 6113 | ca93ac17:1732 | 2 |
| F down, whole outage | 65.2 | 3644 | 55.9 | 12916 | ca93ac17:3643, 8a88e3dd:1 | 6 |
| F back, until the hand-back | 16.6 | 939 | 56.7 | 4410 | ca93ac17:910, 8a88e3dd:29 | 0 |
| after the hand-back | 10.0 | 567 | 56.5 | 2614 | 8a88e3dd:567 | 0 |

## Heights with a view > 0

| Height | Time from F stop (s) | View | Proposer | Hand-back height |
|---:|---:|---:|---|---|
| 567 | 13 | 1 | ca93ac17 | no |
| 1024 | 496 | 1 | ca93ac17 | yes |
| 2048 | 1595 | 1 | ca93ac17 | yes |
| 2239 | 1803 | 1 | ca93ac17 | no |
| 3072 | 2725 | 1 | ca93ac17 | yes |
| 4096 | 3796 | 1 | ca93ac17 | yes |

During the outage: 6 heights with a view > 0; 4 at hand-back heights; 2 elsewhere (heights 567, 2239).
Hand-back heights during the outage: 1024, 2048, 3072, 4096.

First hand-back height after F returned: 5120, view 0, proposer 8a88e3dd (F); the next 20 heights proposed by {'8a88e3dd': 20}.
