"""Pure API35 frame-export validation; no I/O and no performance acceptance floor.

The caller must parse samples from the same raw bytes whose SHA/size it supplied
in files['samples.json']; a parsed dict cannot recover original JSON formatting.
False includes malformed, incomplete or internally inconsistent measurements.
"""
import hashlib
import json
import math
import re
import uuid

FRAME_COLUMNS = ['frame_time_ns', 'callback_ns', 'audio_seconds', 'playback_active', 'refresh_rate_hz', 'mode_id']
METRICS = ['vsync_ns', 'total_duration_ns', 'draw_duration_ns', 'layout_measure_duration_ns',
           'input_handling_duration_ns', 'first_draw', 'deadline_ns']
METRIC_COLUMNS = METRICS + ['received_ns', 'dropped_since_last']
EXTRA_METRICS = ['unknown_delay_duration_ns', 'animation_duration_ns', 'swap_buffers_duration_ns', 'gpu_duration_ns']
GC_KEYS = ['art.gc.gc-count', 'art.gc.gc-time', 'art.gc.bytes-allocated', 'art.gc.bytes-freed']
CLEANUP = ['collector_closed', 'activities_audio_workers_closed', 'lifecycle_removed',
           'calibration_restored', 'owned_records_removed', 'owned_fixture_removed']
INTERVAL_SCOPE = 'Consecutive observations whose audio-position span overlaps this window, including boundary-crossing gaps'


def need(condition):
    if not condition:
        raise ValueError('Frame evidence does not match the registered measurement')


def integer(value, minimum=0):
    return type(value) is int and minimum <= value <= 2**63 - 1


def number(value):
    return type(value) in (int, float) and math.isfinite(value)


def same(actual, expected):
    if type(expected) is dict:
        return type(actual) is dict and actual.keys() == expected.keys() and all(same(actual[k], v) for k, v in expected.items())
    if type(expected) is list:
        return type(actual) is list and len(actual) == len(expected) and all(same(a, b) for a, b in zip(actual, expected))
    if type(expected) is float:
        return number(actual) and actual == expected
    return type(actual) is type(expected) and actual == expected


def percentiles(values):
    ordered = sorted(values)
    result = {'n': len(ordered)}
    for name, rank in [('p50', .50), ('p95', .95), ('p99', .99)]:
        result[name] = ordered[max(0, math.ceil(rank * len(ordered)) - 1)] / 1e6 if ordered else None
    result['max'] = ordered[-1] / 1e6 if ordered else None
    return result


def fraction(numerator, denominator):
    return numerator / denominator if denominator else None


def complete_frame_report(report, samples, files, token):
    """Return bool after recomputing raw joins, counts, nearest-rank summaries."""
    try:
        need(type(report) is dict and type(samples) is dict and type(files) is dict)
        need(type(token) is str and re.fullmatch('[0-9a-f]{32}', token) is not None)
        need(report['status'] == 'passed' and report['measurement_complete'] is True and report['incomplete_reasons'] == [])
        version = report['schema_version']
        need(type(version) is int and version in (1, 2))
        metric_names = METRICS + (EXTRA_METRICS if version == 2 else [])
        need(set(samples) == {'schema_version', 'owner_token', 'fixture_song_id', 'frame_columns', 'metric_columns', 'frames', 'metrics'})
        need(type(samples['schema_version']) is int and samples['schema_version'] == version)
        need(report['owner_token'] == samples['owner_token'] == token)
        song_id = report['fixture_song_id']
        need(type(song_id) is str and str(uuid.UUID(song_id)) == song_id and uuid.UUID(song_id).version == 4)
        need(samples['fixture_song_id'] == song_id and all(report['cleanup'].get(key) is True for key in CLEANUP))
        need(not any(key.endswith('_error') for key in report['cleanup']) and 'error' not in report)
        need(same(report['bounds'], {'sample_cap_each': 4096, 'observation_ms_after_launch': 55000,
                                   'runner_instrumentation_timeout_seconds': 120, 'collector_cleanup_ms': 5000}))
        metadata = report['samples']; exported = files['samples.json']
        need(set(metadata) == {'file', 'bytes', 'sha256'} and metadata['file'] == 'samples.json')
        need(integer(metadata['bytes'], 1) and metadata['bytes'] <= 4 * 1024 * 1024 and re.fullmatch('[0-9a-f]{64}', metadata['sha256']) is not None)
        need(type(exported['bytes']) is int and exported['bytes'] == metadata['bytes'] and exported['sha256'] == metadata['sha256'])
        need(same(samples['frame_columns'], FRAME_COLUMNS) and same(samples['metric_columns'], metric_names + ['received_ns', 'dropped_since_last']))
        frames, metrics = samples['frames'], samples['metrics']
        need(type(frames) is list and type(metrics) is list and 0 < len(frames) <= 4096 and 0 < len(metrics) <= 4096)
        for row in frames:
            need(type(row) is list and len(row) == 6)
            need(integer(row[0]) and integer(row[1]) and row[1] >= row[0] and number(row[2]))
            need(type(row[3]) is bool and number(row[4]) and row[4] > 0 and integer(row[5]) and row[5] <= 2**31 - 1)
        for row in metrics:
            need(type(row) is list and len(row) == len(metric_names) + 2 and all(integer(v, -1) for v in row[:-2]))
            need(row[5] in (-1, 0, 1) and integer(row[-2]) and integer(row[-1]) and row[-1] <= 2**31 - 1)
        env = report['environment']
        need(type(env['sdk_int']) is int and env['sdk_int'] == 35 and env['hardware_accelerated'] is True)
        need(env['native_completed'] is True and env['native_playback_observed'] is True)
        need(integer(env['mode_id_start']) and integer(env['mode_id_end']) and env['mode_id_end'] == env['mode_id_start'])
        need(number(env['refresh_rate_hz_start']) and number(env['refresh_rate_hz_end']) and env['refresh_rate_hz_start'] > 0 and env['refresh_rate_hz_end'] == env['refresh_rate_hz_start'])
        need(integer(env['display_id']) and all(type(env[k]) is str and bool(env[k]) for k in ('build_fingerprint', 'model')))
        need(all(row[4] == env['refresh_rate_hz_start'] and row[5] == env['mode_id_start'] for row in frames))
        need(all(integer(env[key], 1) for key in ('width', 'height', 'density_dpi')))
        native = report['native_audio']
        need(native['native_class'] == 'android.media.MediaPlayer' and native['is_playing'] is True and native['native_duration_ms'] == 20000)
        need(integer(native['native_position_ms']) and native['native_position_ms'] <= 20000 and type(native['audio_timestamp_available']) is bool)
        need(number(native['clock_rate']) and native['clock_rate'] > 0 if native['audio_timestamp_available'] else native['clock_rate'] is None)
        fixture = report['fixture']; need(fixture['manual_timing'] is True and fixture['analyzer_used'] is False)
        notes = [{'timeSeconds': t, 'lane': i % 3, 'stage': int(t / 4)} for i, t in enumerate((2., 4., 6., 8.))]
        for k in range(33):
            t = 10. + .25 * k
            notes += [{'timeSeconds': t, 'lane': lane, 'stage': int(t / 4)} for lane in ([0, 2] if k % 4 == 0 else [k % 3])]
        chart = {'algorithmVersion': 'frame-metrics-fixture-v1', 'fingerprint': hashlib.sha256(song_id.encode()).hexdigest(),
                 'difficulty': 'EXTREME', 'variant': 0, 'durationSeconds': 20., 'estimatedBpm': None,
                 'stages': [{'index': i, 'startSeconds': i * 4., 'endSeconds': (i + 1) * 4.} for i in range(5)], 'notes': notes}
        need(same(fixture['chart'], chart))
        need(fixture['chart_sha256'] == hashlib.sha256(json.dumps(chart, separators=(',', ':')).encode()).hexdigest())
        need(all(re.fullmatch('[0-9a-f]{64}', fixture[key]) is not None for key in ('audio_sha256', 'document_sha256')))
        event, hit = report['input_dispatch'], report['input_result']
        need(event['path'] == 'UiAutomation.injectInputEvent(sync=false), current uptime, touchscreen DOWN/UP')
        need(event['target_seconds'] == 12.25 and number(event['event_audio_seconds']) and 12.25 <= event['event_audio_seconds'] <= 12.33)
        need(event['down_accepted'] is True and event['up_accepted'] is True and integer(event['down_uptime_ms']) and integer(event['up_uptime_ms']))
        need(event['up_uptime_ms'] >= event['down_uptime_ms'] and number(event['x_screen']) and number(event['y_screen']))
        need(type(hit['note_index']) is int and hit['note_index'] == 16 and hit['note_seconds'] == 12.25)
        need(number(hit['observed_audio_seconds']) and hit['observed_audio_seconds'] >= event['event_audio_seconds'])
        # tap-score-v1: one x1 hit; this fixed 46-note chart has 121000 ideal weighted units.
        need(hit['judgement'] in {'PERFECT_PLUS', 'PERFECT', 'GREAT'})
        need(all(type(hit[key]) is int and hit[key] == 0 for key in ('score_before', 'stray_before', 'stray_after')))
        need(type(hit['score_after']) is int and hit['score_after'] == {'PERFECT_PLUS': 8264, 'PERFECT': 6612, 'GREAT': 4132}[hit['judgement']])
        index = {row[0]: i for i, row in enumerate(frames)}
        joined = [[] for _ in frames]; unmatched = 0
        for row in metrics:
            if row[0] in index: joined[index[row[0]]].append(row)
            else: unmatched += 1
        observations = {'choreographer_frames': len(frames), 'frame_metrics_reports': len(metrics), 'frame_overflow': 0,
                        'metrics_overflow': 0, 'dropped_reports': sum(row[-1] for row in metrics),
                        'unmatched_metrics_all_phases': unmatched, 'duplicate_choreographer_timestamps': len(frames) - len(index),
                        'unavailable_by_metric_all_phases': {key: sum(row[c] < 0 for row in metrics) for c, key in enumerate(metric_names)}}
        need(same(report['observations'], observations))
        need(observations['dropped_reports'] == 0 and len(index) == len(frames) and all(row[0] >= 0 for row in metrics))
        need(all(a[0] < b[0] and a[1] <= b[1] for a, b in zip(frames, frames[1:])))
        if version == 2:
            candidates = [(i, row) for i, row in enumerate(metrics) if row[0] in index and frames[index[row[0]]][3]
                          and len(joined[index[row[0]]]) == 1 and row[1] >= 0]
            candidates.sort(key=lambda item: (-item[1][1], item[1][0]))
            top = [{'frame_index': index[row[0]], 'metric_index': i, 'audio_seconds': frames[index[row[0]]][2],
                    'metrics': dict(zip(metric_names, row[:-2])),
                    'available': {name: value >= 0 for name, value in zip(metric_names, row[:-2])}}
                   for i, row in candidates[:10]]
            need(same(report['top_total_playback_candidate_count'], len(candidates)) and same(report['top_total_playback_frames'], top))
        need(type(report['windows']) is list and len(report['windows']) == 2)
        for saved, (name, start, end) in zip(report['windows'], [('sparse', 2., 8.), ('dense', 12., 18.)]):
            selected = [i for i, row in enumerate(frames) if row[3] and start <= row[2] < end]
            missing = sum(not joined[i] for i in selected)
            ambiguous = sum(len(joined[i]) > 1 for i in selected)
            single = [joined[i][0] for i in selected if len(joined[i]) == 1]
            first = sum(row[5] == 1 for row in single); unavailable = sum(row[5] not in (0, 1) for row in single)
            rows = [row for row in single if row[5] == 0]
            durations = {METRICS[c].removesuffix('_ns'): percentiles([row[c] for row in rows if row[c] >= 0]) for c in range(1, 5)}
            unavailable += sum(row[c] < 0 for row in rows for c in range(1, 5))
            total = [row for row in rows if row[1] >= 0]
            over = sum(row[1] > 1e9 / frames[index[row[0]]][4] for row in total)
            deadlines = [row for row in total if row[6] > 0]; late = sum(row[1] >= row[6] for row in deadlines)
            intervals = [b[0] - a[0] for a, b in zip(frames, frames[1:]) if a[3] and a[2] < end and b[2] > start and b[0] > a[0]]
            expected = {'id': name, 'audio_range_half_open_seconds': [start, end], 'choreographer_count': len(selected),
                'retained_metrics_count': len(rows), 'unmatched_choreographer': missing, 'ambiguous_metrics_join': ambiguous,
                'first_draw_excluded': first, 'unavailable_required_metric_values': unavailable, 'duration_ms': durations,
                'unavailable_by_metric_in_joined_window': {key: sum(row[c] < 0 for i in selected for row in joined[i]) for c, key in enumerate(metric_names)},
                'choreographer_interval_ms': percentiles(intervals), 'interval_scope': INTERVAL_SCOPE,
                'refresh_budget_available_count': len(total), 'refresh_budget_exceeded_count': over, 'refresh_budget_exceeded_fraction': fraction(over, len(total)),
                'deadline_available_count': len(deadlines), 'deadline_not_met_count': late, 'deadline_not_met_fraction': fraction(late, len(deadlines)),
                'observed_audio_first': frames[selected[0]][2] if selected else None, 'observed_audio_last': frames[selected[-1]][2] if selected else None}
            if version == 2:
                expected['additional_duration_ms'] = {metric_names[c].removesuffix('_ns'): percentiles([row[c] for row in rows if row[c] >= 0]) for c in range(7, 11)}
            need(same(saved, expected) and rows and intervals and missing == ambiguous == unavailable == 0)
        before, after, delta = report['memory_before'], report['memory_after'], report['memory_delta']
        for memory in (before, after):
            need(integer(memory['elapsed_realtime_ms']) and integer(memory['total_pss_kib']) and set(memory['runtime']) == set(GC_KEYS))
            need(all(v is None or integer(v) for v in memory['runtime'].values()))
        need(after['elapsed_realtime_ms'] >= before['elapsed_realtime_ms'])
        changes = {key: b - a if a is not None and b is not None and b >= a else None
                   for key in GC_KEYS for a, b in [(before['runtime'][key], after['runtime'][key])]}
        need(same(delta, {'pss_kib': after['total_pss_kib'] - before['total_pss_kib'], 'runtime': changes}))
        return True
    except (KeyError, TypeError, ValueError, OverflowError, IndexError, AttributeError):
        return False
