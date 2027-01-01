/**
 * Benchmark data behind the performance page's charts. Same numbers as the tables on that page and, for the worker
 * counts, the CSV in docs/benchmarks/. In TPS (uncapped: mean, min, max) on a dual Xeon E5-2699 v3 VM, unless a
 * constant says otherwise.
 */
export type Sample = { mean: number; min: number; max: number };
export type Workload = { key: string; name: string; detail: string; lithium: Sample; byWorkers: [number, Sample][] };

const s = (mean: number, min: number, max: number): Sample => ({ mean, min, max });

export const DEFAULT_WORKERS = 36;

export const workerScaling: Workload[] = [
  {
    key: 'uniform4096',
    name: 'Spread out',
    detail: '4,096 zombies, four per chunk',
    lithium: s(25.5, 22.9, 27.0),
    byWorkers: [
      [2, s(73, 72, 75)],
      [4, s(117, 113, 122)],
      [8, s(176, 169, 187)],
      [16, s(278, 264, 301)],
      [24, s(337, 326, 348)],
      [32, s(376, 362, 383)],
      [36, s(367, 340, 394)],
      [48, s(371, 348, 389)],
      [64, s(319, 290, 353)],
      [72, s(224, 219, 232)],
    ],
  },
  {
    key: 'dense700',
    name: 'Crowded base',
    detail: '700 mixed mobs in 4×4 chunks',
    lithium: s(206, 188, 223),
    byWorkers: [
      [2, s(554, 526, 581)],
      [4, s(778, 704, 826)],
      [8, s(1129, 1020, 1250)],
      [16, s(1605, 1471, 1754)],
      [24, s(1621, 909, 2083)],
      [32, s(1871, 1282, 2273)],
      [36, s(1887, 1639, 2222)],
      [48, s(1895, 1639, 2174)],
      [64, s(1845, 1563, 2083)],
      [72, s(1080, 962, 1266)],
    ],
  },
  {
    key: 'brawl600',
    name: 'Combat',
    detail: '600 mobs fighting in an arena',
    lithium: s(27.9, 25.6, 30.6),
    byWorkers: [
      [2, s(86, 82, 89)],
      [4, s(126, 123, 131)],
      [8, s(192, 185, 200)],
      [16, s(280, 267, 301)],
      [24, s(304, 296, 317)],
      [32, s(292, 282, 303)],
      [36, s(298, 286, 313)],
      [48, s(288, 279, 309)],
      [64, s(299, 271, 322)],
      [72, s(291, 265, 306)],
    ],
  },
];

export type Pair = { label: string; before: number; after: number; change: string };

/** The JVM flags against none, 36 workers (the performance page's flags table, all-flags column). */
export const jvmFlags: Pair[] = [
  { label: 'Spread out', before: 372, after: 613, change: '+65%' },
  { label: 'Crowded base', before: 1965, after: 2678, change: '+36%' },
  { label: 'Combat', before: 295, after: 329, change: '+12%' },
];

/**
 * The longest standstill for a crowd in ms, at `a413ce0` and with this version: means of two runs on a Ryzen 5 9600X.
 */
export const stutters: Pair[] = [
  { label: 'Nothing', before: 82, after: 53, change: '−36%' },
  { label: 'World saved', before: 118, after: 53, change: '−55%' },
  { label: '20 players join', before: 201, after: 61, change: '−70%' },
  { label: '500 zombies appear', before: 334, after: 55, change: '−84%' },
  { label: '500 zombies die', before: 320, after: 108, change: '−66%' },
  { label: '40 TNT explode', before: 359, after: 70, change: '−80%' },
  { label: '64,000 blocks to stone', before: 1484, after: 122, change: '−92%' },
  { label: '64,000 blocks to air', before: 1506, after: 65, change: '−96%' },
  { label: '4,000 zombies more', before: 1086, after: 88, change: '−92%' },
  { label: '20 to new terrain', before: 525, after: 168, change: '−68%' },
  { label: '20 respawn far away', before: 2187, after: 87, change: '−96%' },
  { label: '20 to the Nether', before: 231, after: 115, change: '−50%' },
  { label: '20 to the End', before: 210, after: 63, change: '−70%' },
];

export const datasets = { jvmFlags, stutters };
