"""Hand-computed schema2 extension cases; unchanged schema1 tests run separately."""
import copy
import unittest

from frame_metrics_validation import complete_frame_report, METRICS, EXTRA_METRICS
from test_frame_metrics_validation import TOKEN, example, bind, stats

NAMES = METRICS + EXTRA_METRICS


def top_row(samples, metric_index):
    row = samples['metrics'][metric_index]
    frame_index = [f[0] for f in samples['frames']].index(row[0])
    return dict(frame_index=frame_index, metric_index=metric_index, audio_seconds=samples['frames'][frame_index][2],
                metrics=dict(zip(NAMES, row[:-2])), available={name: row[c] >= 0 for c, name in enumerate(NAMES)})


def example_v2():
    report, samples, _ = example()
    report['schema_version'] = samples['schema_version'] = 2
    samples['metric_columns'] = NAMES + ['received_ns', 'dropped_since_last']
    extras = [(1, 2, -1, 4), (90, 90, -1, 90), (3, 4, -1, 6),
              (2, 3, -1, 5), (4, 5, -1, 7), (6, 7, -1, 9), (-1, -1, -1, -1)]
    samples['metrics'] = [r[:7] + [int(x*1e6) if x >= 0 else -1 for x in extra] + r[7:]
                          for r, extra in zip(samples['metrics'], extras)]
    # Additional frames all outside both registered windows; raw observation cadence is unchanged there.
    extra_frames = [[1_410_000_000+i*10_000_000, 1_410_000_001+i*10_000_000, 9.+.25*i, True, 60., 1] for i in range(4)]
    samples['frames'][5:5] = extra_frames
    f = samples['frames']; m = samples['metrics']
    for frame_index, total_ms, first in [(0, 500, -1), (4, -1, 0), (9, 500, 0),
                                        (5, 55, 0), (6, 55, 0), (7, 55, 0), (8, 55, 0), (14, 900, 0)]:
        m.append([f[frame_index][0], int(total_ms*1e6) if total_ms >= 0 else -1, 0, 0, 0, first,
                  16_000_000, 0, 0, 0, 0, f[frame_index][1]+1, 0])
    report['observations'].update(choreographer_frames=15, frame_metrics_reports=15)
    global_missing = report['observations']['unavailable_by_metric_all_phases']
    global_missing.update(total_duration_ns=1, first_draw=1)
    global_missing.update(dict(zip(EXTRA_METRICS, [1, 1, 7, 1])))
    for dense, window in enumerate(report['windows']):
        window['unavailable_by_metric_in_joined_window'].update(dict(zip(EXTRA_METRICS, [0, 0, 3, 0])))
        window['additional_duration_ms'] = {
            'unknown_delay_duration': stats(3, 4., 6., 6., 6.) if dense else stats(2, 1., 3., 3., 3.),
            'animation_duration': stats(3, 5., 7., 7., 7.) if dense else stats(2, 2., 4., 4., 4.),
            'swap_buffers_duration': stats(0, None, None, None, None),
            'gpu_duration': stats(3, 7., 9., 9., 9.) if dense else stats(2, 4., 6., 6., 6.)}
    # Twelve candidates. Two 500ms rows tie by earliest VSYNC; four 55ms rows tie too.
    # 900ms nonplaying EOF, unmatched raw row and -1 TOTAL are deliberately absent.
    report['top_total_playback_candidate_count'] = 12
    report['top_total_playback_frames'] = [top_row(samples, i) for i in [7, 9, 5, 10, 11, 12, 13, 4, 2, 3]]
    return report, samples, bind(report, samples)


class FrameValidationV2Tests(unittest.TestCase):
    def test_optional_percentiles_and_exact_top10_with_ties(self):
        report, samples, files = example_v2()
        self.assertTrue(complete_frame_report(report, samples, files, TOKEN))

    def test_all_four_optional_metrics_unavailable_can_still_complete(self):
        report, samples, _ = example_v2()
        for row in samples['metrics']: row[7:11] = [-1]*4
        report['observations']['unavailable_by_metric_all_phases'].update({key: 15 for key in EXTRA_METRICS})
        for window in report['windows']:
            window['unavailable_by_metric_in_joined_window'].update({key: 3 for key in EXTRA_METRICS})
            window['additional_duration_ms'] = {key.removesuffix('_ns'): stats(0, None, None, None, None) for key in EXTRA_METRICS}
        report['top_total_playback_frames'] = [top_row(samples, row['metric_index']) for row in report['top_total_playback_frames']]
        self.assertTrue(complete_frame_report(report, samples, bind(report, samples), TOKEN))

    def test_first_draw_stays_in_global_top_but_not_window_percentiles(self):
        report, samples, _ = example_v2()
        samples['metrics'][1][1] = 750_000_000  # Existing excluded FIRST_DRAW=1 in sparse window.
        report['top_total_playback_frames'] = [top_row(samples, 1)] + report['top_total_playback_frames'][:9]
        self.assertTrue(complete_frame_report(report, samples, bind(report, samples), TOKEN))

    def test_ambiguous_join_outside_windows_is_excluded_from_top(self):
        report, samples, _ = example_v2(); samples['metrics'].append(copy.deepcopy(samples['metrics'][7]))
        report['observations']['frame_metrics_reports'] = 16
        report['observations']['unavailable_by_metric_all_phases']['first_draw'] = 2
        report['top_total_playback_candidate_count'] = 11
        report['top_total_playback_frames'] = [top_row(samples, i) for i in [9, 5, 10, 11, 12, 13, 4, 2, 3, 0]]
        self.assertTrue(complete_frame_report(report, samples, bind(report, samples), TOKEN))

    def test_fewer_than_ten_candidates_exports_every_valid_row(self):
        report, samples, _ = example_v2(); samples['metrics'] = samples['metrics'][:7]
        report['observations']['frame_metrics_reports'] = 7
        report['observations']['unavailable_by_metric_all_phases'].update(total_duration_ns=0, first_draw=0)
        report['top_total_playback_candidate_count'] = 6
        report['top_total_playback_frames'] = [top_row(samples, i) for i in [5, 4, 2, 3, 0, 1]]
        self.assertTrue(complete_frame_report(report, samples, bind(report, samples), TOKEN))

    def test_top_and_optional_summary_tampering_is_rejected(self):
        changes = [
            lambda r, s: r.update(top_total_playback_candidate_count=11),
            lambda r, s: r['top_total_playback_frames'].reverse(),
            lambda r, s: r['top_total_playback_frames'].__setitem__(slice(0, 2), r['top_total_playback_frames'][:2][::-1]),
            lambda r, s: r['top_total_playback_frames'].pop(),
            lambda r, s: r['top_total_playback_frames'].append(top_row(s, 0)),
            lambda r, s: r['top_total_playback_frames'].__setitem__(0, top_row(s, 14)),
            lambda r, s: r['top_total_playback_frames'][0]['available'].update(first_draw=True),
            lambda r, s: r['top_total_playback_frames'][0]['available'].update(gpu_duration_ns=1),
            lambda r, s: r['top_total_playback_frames'][0]['metrics'].update(gpu_duration_ns=-1),
            lambda r, s: r['windows'][0]['additional_duration_ms']['unknown_delay_duration'].update(p95=90.),
            lambda r, s: r['windows'][0]['additional_duration_ms']['swap_buffers_duration'].update(n=1, p50=0.),
            lambda r, s: r['observations']['unavailable_by_metric_all_phases'].update(gpu_duration_ns=0),
            lambda r, s: r['windows'][0]['unavailable_by_metric_in_joined_window'].update(swap_buffers_duration_ns=2),
        ]
        for change in changes:
            with self.subTest(case=changes.index(change)):
                report, samples, _ = example_v2(); change(report, samples)
                self.assertFalse(complete_frame_report(report, samples, bind(report, samples), TOKEN))

    def test_extension_schema_and_raw_numeric_types_remain_strict(self):
        changes = [lambda r, s: r.update(schema_version=1), lambda r, s: s.update(schema_version=1),
            lambda r, s: s.update(metric_columns=s['metric_columns'][:7]+s['metric_columns'][8:9]+s['metric_columns'][7:8]+s['metric_columns'][9:]),
            lambda r, s: s['metrics'][0].__setitem__(7, True), lambda r, s: s['metrics'][0].__setitem__(8, 1.0),
            lambda r, s: s['metrics'][0].__setitem__(9, -2), lambda r, s: s['metrics'][0].__setitem__(10, float('nan')),
            lambda r, s: s['metrics'][0].pop(), lambda r, s: s['metrics'][0].__setitem__(12, 1)]
        for change in changes:
            with self.subTest(case=changes.index(change)):
                report, samples, _ = example_v2(); change(report, samples)
                self.assertFalse(complete_frame_report(report, samples, bind(report, samples), TOKEN))


if __name__ == '__main__':
    unittest.main()
