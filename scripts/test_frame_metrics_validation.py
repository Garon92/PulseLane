"""Small host-only, hand-computed export examples; no device or JVM access."""
import copy
import hashlib
import json
import unittest

from frame_metrics_validation import complete_frame_report, FRAME_COLUMNS, METRIC_COLUMNS, METRICS, GC_KEYS, CLEANUP, INTERVAL_SCOPE

TOKEN = 'a' * 32
SONG = 'c73b744a-fcad-443e-9f10-53ff37242f37'


def stats(n, p50, p95, p99, maximum):
    return dict(n=n, p50=p50, p95=p95, p99=p99, max=maximum)


def bind(report, samples):
    raw = json.dumps(samples, separators=(',', ':')).encode()
    metadata = {'bytes': len(raw), 'sha256': hashlib.sha256(raw).hexdigest()}
    report['samples'] = {'file': 'samples.json', **metadata}
    return {'samples.json': metadata}


def example():
    # Deliberately slow 100ms observation intervals and totals up to 60ms: no FPS floor.
    positions = [1.9, 2., 3., 7.5, 8.1, 11.9, 12., 12.25, 17.5, 18.1, 20.]
    frames = [[1_000_000_000 + i * 100_000_000, 1_000_000_001 + i * 100_000_000,
               t, t != 20., 60., 1] for i, t in enumerate(positions)]
    metrics = []
    for index, total, draw, layout, input_ms, first, deadline in [
            (1, 10, 2, 1, 0, 0, 16), (2, 5, 1, .5, 0, 1, 16),
            (3, 30, 6, 3, .2, 0, -1), (6, 20, 4, 2, .1, 0, 16),
            (7, 40, 8, 4, .3, 0, 16), (8, 60, 12, 6, .5, 0, 16)]:
        metrics.append([frames[index][0], *[int(v * 1e6) for v in (total, draw, layout, input_ms)],
                        first, int(deadline * 1e6) if deadline >= 0 else -1, frames[index][1] + 1, 0])
    # An unmatched report outside measured cohorts is explicitly counted, not called jank.
    metrics.append([99, 1, 1, 1, 1, 0, -1, frames[-1][1], 0])
    samples = {'schema_version': 1, 'owner_token': TOKEN, 'fixture_song_id': SONG,
               'frame_columns': FRAME_COLUMNS[:], 'metric_columns': METRIC_COLUMNS[:], 'frames': frames, 'metrics': metrics}
    windows = []
    for dense in (False, True):
        unavailable = {key: 0 for key in METRICS}; unavailable['deadline_ns'] = 0 if dense else 1
        windows.append({'id': 'dense' if dense else 'sparse', 'audio_range_half_open_seconds': [12., 18.] if dense else [2., 8.],
            'choreographer_count': 3, 'retained_metrics_count': 3 if dense else 2, 'unmatched_choreographer': 0,
            'ambiguous_metrics_join': 0, 'first_draw_excluded': 0 if dense else 1, 'unavailable_required_metric_values': 0,
            'duration_ms': {
                'total_duration': stats(3, 40., 60., 60., 60.) if dense else stats(2, 10., 30., 30., 30.),
                'draw_duration': stats(3, 8., 12., 12., 12.) if dense else stats(2, 2., 6., 6., 6.),
                'layout_measure_duration': stats(3, 4., 6., 6., 6.) if dense else stats(2, 1., 3., 3., 3.),
                'input_handling_duration': stats(3, .3, .5, .5, .5) if dense else stats(2, 0., .2, .2, .2)},
            'unavailable_by_metric_in_joined_window': unavailable,
            'choreographer_interval_ms': stats(3, 100., 100., 100., 100.), 'interval_scope': INTERVAL_SCOPE,
            'refresh_budget_available_count': 3 if dense else 2, 'refresh_budget_exceeded_count': 3 if dense else 1,
            'refresh_budget_exceeded_fraction': 1. if dense else .5,
            'deadline_available_count': 3 if dense else 1, 'deadline_not_met_count': 3 if dense else 0,
            'deadline_not_met_fraction': 1. if dense else 0., 'observed_audio_first': 12. if dense else 2.,
            'observed_audio_last': 17.5 if dense else 7.5})
    notes = [dict(timeSeconds=t, lane=i % 3, stage=int(t / 4)) for i, t in enumerate((2., 4., 6., 8.))]
    notes += [dict(timeSeconds=10. + .25*k, lane=lane, stage=int((10. + .25*k)/4))
              for k in range(33) for lane in ([0, 2] if k % 4 == 0 else [k % 3])]
    chart = {'algorithmVersion': 'frame-metrics-fixture-v1', 'fingerprint': hashlib.sha256(SONG.encode()).hexdigest(),
             'difficulty': 'EXTREME', 'variant': 0, 'durationSeconds': 20., 'estimatedBpm': None,
             'stages': [dict(index=i, startSeconds=i*4., endSeconds=(i+1)*4.) for i in range(5)], 'notes': notes}
    global_unavailable = {key: 0 for key in METRICS}; global_unavailable['deadline_ns'] = 2
    report = {'schema_version': 1, 'owner_token': TOKEN, 'fixture_song_id': SONG, 'status': 'passed',
        'measurement_complete': True, 'incomplete_reasons': [], 'cleanup': {key: True for key in CLEANUP},
        'bounds': dict(sample_cap_each=4096, observation_ms_after_launch=55000, runner_instrumentation_timeout_seconds=120, collector_cleanup_ms=5000),
        'environment': dict(sdk_int=35, hardware_accelerated=True, native_completed=True, native_playback_observed=True,
                            display_id=0, build_fingerprint='registered-synthetic-export', model='fixture',
                            mode_id_start=1, mode_id_end=1, refresh_rate_hz_start=60., refresh_rate_hz_end=60., width=540, height=1200, density_dpi=210),
        'native_audio': dict(native_class='android.media.MediaPlayer', is_playing=True, native_duration_ms=20000,
                             native_position_ms=10, audio_timestamp_available=True, clock_rate=1.),
        'fixture': dict(chart=chart, chart_sha256=hashlib.sha256(json.dumps(chart, separators=(',', ':')).encode()).hexdigest(),
                        audio_sha256='b'*64, document_sha256='c'*64, manual_timing=True, analyzer_used=False),
        'input_dispatch': dict(target_seconds=12.25, event_audio_seconds=12.26, down_accepted=True, up_accepted=True,
                               path='UiAutomation.injectInputEvent(sync=false), current uptime, touchscreen DOWN/UP',
                               down_uptime_ms=12300, up_uptime_ms=12301, x_screen=100., y_screen=800.),
        'input_result': dict(note_index=16, note_seconds=12.25, observed_audio_seconds=12.28,
                             judgement='PERFECT_PLUS', score_before=0, score_after=8264, stray_before=0, stray_after=0),
        'observations': dict(choreographer_frames=11, frame_metrics_reports=7, frame_overflow=0, metrics_overflow=0,
                             dropped_reports=0, unmatched_metrics_all_phases=1, duplicate_choreographer_timestamps=0,
                             unavailable_by_metric_all_phases=global_unavailable), 'windows': windows,
        'memory_before': dict(elapsed_realtime_ms=1000, total_pss_kib=2000, runtime={k: 10 for k in GC_KEYS}),
        'memory_after': dict(elapsed_realtime_ms=22000, total_pss_kib=2100, runtime={k: 20 for k in GC_KEYS}),
        'memory_delta': dict(pss_kib=100, runtime={k: 10 for k in GC_KEYS})}
    return report, samples, bind(report, samples)


class FrameValidationTests(unittest.TestCase):
    def test_complete_slow_measurement_and_optional_unavailable_deadlines(self):
        report, samples, files = example()
        self.assertTrue(complete_frame_report(report, samples, files, TOKEN))

    def test_failures_cannot_be_promoted_by_summary_flags(self):
        mutations = [
            lambda r, s, f: r.update(status='inconclusive'), lambda r, s, f: r.update(measurement_complete=False),
            lambda r, s, f: r.update(owner_token='d'*32), lambda r, s, f: s.update(fixture_song_id='wrong'),
            lambda r, s, f: r['cleanup'].update(collector_closed=False),
            lambda r, s, f: r['environment'].update(native_completed=False),
            lambda r, s, f: r['input_result'].update(judgement='MISS'),
            lambda r, s, f: r['input_result'].update(score_after=1000000),
            lambda r, s, f: r['input_result'].update(stray_after=1),
            lambda r, s, f: f['samples.json'].update(sha256='0'*64),
            lambda r, s, f: f['samples.json'].update(bytes=f['samples.json']['bytes']+1),
            lambda r, s, f: r['windows'][0]['duration_ms']['total_duration'].update(p95=29.),
            lambda r, s, f: r['windows'][0].update(first_draw_excluded=0),
            lambda r, s, f: r['windows'][0].update(audio_range_half_open_seconds=[2., 8.1]),
            lambda r, s, f: r['memory_delta']['runtime'].update({'art.gc.gc-count': 0}),
        ]
        for mutation in mutations:
            with self.subTest(mutation=mutations.index(mutation)):
                report, samples, files = example(); mutation(report, samples, files)
                self.assertFalse(complete_frame_report(report, samples, files, TOKEN))

    def test_raw_types_bounds_and_join_are_verified_after_rehash(self):
        mutations = [
            lambda s: s['frames'][0].__setitem__(0, True), lambda s: s['frames'][0].__setitem__(2, float('nan')),
            lambda s: s['frames'][0].__setitem__(4, float('inf')), lambda s: s['frames'][0].__setitem__(3, 1),
            lambda s: s['metrics'][0].__setitem__(1, 1.0), lambda s: s['metrics'][0].append(1),
            lambda s: s['metrics'][0].__setitem__(0, s['metrics'][0][0]+1),
            lambda s: s['metrics'][0].__setitem__(5, -1), lambda s: s['metrics'][0].__setitem__(2, -1),
            lambda s: s['metrics'][0].__setitem__(0, -1), lambda s: s['metrics'][0].__setitem__(8, 1),
            lambda s: s['metrics'].append(copy.deepcopy(s['metrics'][0])),
            lambda s: s['frames'].extend([s['frames'][-1]]*4096),
            lambda s: s['metrics'].extend([s['metrics'][-1]]*4096),
            lambda s: s['frame_columns'].__setitem__(0, 'receipt_ns'),
            lambda s: s['frames'][4].__setitem__(0, s['frames'][4][0]+10_000_000),
        ]
        for mutation in mutations:
            with self.subTest(mutation=mutations.index(mutation)):
                report, samples, _ = example(); mutation(samples); files=bind(report, samples)
                self.assertFalse(complete_frame_report(report, samples, files, TOKEN))

    def test_correctly_reported_drop_still_cannot_be_complete(self):
        report, samples, _ = example(); samples['metrics'][-1][-1]=1
        report['observations']['dropped_reports']=1
        self.assertFalse(complete_frame_report(report, samples, bind(report, samples), TOKEN))

    def test_all_deadlines_unavailable_is_explicit_valid_optional_data(self):
        report, samples, _ = example()
        for row in samples['metrics']: row[6] = -1
        report['observations']['unavailable_by_metric_all_phases']['deadline_ns'] = 7
        for window in report['windows']:
            window['unavailable_by_metric_in_joined_window']['deadline_ns'] = 3
            window.update(deadline_available_count=0, deadline_not_met_count=0, deadline_not_met_fraction=None)
        self.assertTrue(complete_frame_report(report, samples, bind(report, samples), TOKEN))

    def test_correctly_counted_unavailable_vsync_cannot_complete(self):
        report, samples, _ = example(); samples['metrics'][-1][0] = -1
        report['observations']['unavailable_by_metric_all_phases']['vsync_ns'] = 1
        self.assertFalse(complete_frame_report(report, samples, bind(report, samples), TOKEN))

    def test_correctly_counted_unknown_first_draw_cannot_complete(self):
        report, samples, _ = example(); samples['metrics'][1][5] = -1
        report['observations']['unavailable_by_metric_all_phases']['first_draw'] = 1
        report['windows'][0]['unavailable_by_metric_in_joined_window']['first_draw'] = 1
        report['windows'][0].update(first_draw_excluded=0, unavailable_required_metric_values=1)
        self.assertFalse(complete_frame_report(report, samples, bind(report, samples), TOKEN))


if __name__ == '__main__':
    unittest.main()
