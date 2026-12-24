"""Validate the measured native queue gap and preserved note, not just success flags."""
import math
import re
import uuid


def complete_pause_report(report, files, token):
    def need(value):
        if not value:
            raise ValueError("Incomplete pause boundary evidence")

    def number(value):
        return type(value) in (int, float) and math.isfinite(value)

    def integer(value):
        return type(value) is int

    def clock(value):
        need(all(integer(value[key]) and value[key] >= 0 for key in
                 ('epoch', 'system_nanos', 'sampled_nanos')))
        need(number(value['media_seconds']) and value['media_seconds'] >= 0 and
             number(value['rate']) and value['rate'] >= 0)

    try:
        need(type(report['schema_version']) is int and report['schema_version'] == 1 and report['owner_token'] == token and
             report['status'] == 'passed' and report.get('error') is None)
        need(re.fullmatch('[0-9a-f]{32}', token) is not None and
             str(uuid.UUID(report['fixture_song_id'])) == report['fixture_song_id'])
        need(set(files) == {'report.json'})
        need(all(report[key] is True for key in
                 ('preconditions_proven', 'paused_note_preserved', 'pending_note_preserved')))
        need(all(report['cleanup'][key] is True for key in (
            'worker_gate_released', 'resume_observer_removed', 'activities_audio_workers_closed',
            'lifecycle_removed', 'calibration_restored', 'owned_records_removed', 'owned_fixture_removed')))
        entry, exit, ack = (report[key] for key in ('gate_entry', 'gate_exit', 'pause_ack'))
        request, paused, after, resumed = (report[key] for key in
            ('pause_request', 'ui_paused', 'paused_after_ack', 'first_resumed_advance'))
        anchor, tap = entry['native_timestamp'], request['pause_tap']
        for observation in (entry, exit, ack):
            need(integer(observation['native_player_identity']) and observation['native_player_identity'] != 0)
            need(integer(observation['native_position_ms']) and 0 <= observation['native_position_ms'] <= 10000)
            need(all(integer(observation[key]) and observation[key] >= 0 for key in
                     ('uptime_ms', 'system_nanos', 'timestamp_read_begin_ns', 'snapshot_finished_system_nanos')))
            need(observation['timestamp_read_begin_ns'] <= observation['system_nanos'] <= observation['snapshot_finished_system_nanos'])
            clock(observation['published_clock'])
        need(all(integer(anchor[key]) and anchor[key] >= 0 for key in ('anchor_media_us', 'anchor_system_ns')))
        need(number(anchor['rate']) and anchor['rate'] > 0)
        for click in (tap, report['resume_tap']):
            need(all(integer(click[key]) and click[key] >= 0 for key in ('event_uptime_ms', 'system_nanos')))
        need(integer(paused['paused_at_uptime_ms']) and paused['paused_at_uptime_ms'] >= 0)
        need(entry['native_playing'] is True and entry['transport_state'] == 'PLAYING' and
             0 <= entry['native_position_ms'] < 3300)
        delay = paused['paused_at_uptime_ms'] - tap['event_uptime_ms']
        projected = anchor['anchor_media_us'] / 1e6 + (tap['system_nanos'] - anchor['anchor_system_ns']) / 1e9 * anchor['rate']
        saved = report['request_anchor_projection']
        need(integer(saved['ui_callback_delay_ms']) and number(saved['at_tap_seconds']))
        need(0 <= delay <= 100 and saved['ui_callback_delay_ms'] == delay and
             math.isclose(saved['at_tap_seconds'], projected, rel_tol=0, abs_tol=1e-9))
        need(2.85 <= projected and projected + delay / 1000 * anchor['rate'] < 3.30)
        fault = report['fault_injection']
        need(all(integer(fault[key]) and fault[key] >= 0 for key in
                 ('target_after_ui_paused_ms', 'hard_wait_limit_ms', 'target_release_uptime_ms')))
        need(fault['target_after_ui_paused_ms'] == 700 and fault['hard_wait_limit_ms'] == 1000)
        need(fault['target_release_uptime_ms'] == paused['paused_at_uptime_ms'] + 700)
        need(all(integer(exit[key]) and exit[key] >= 0 for key in
                 ('latch_exit_elapsed_ms', 'latch_started_elapsed_ms', 'latch_exit_uptime_ms')))
        need(exit['latch_released_explicitly'] is True and
             0 <= exit['latch_exit_elapsed_ms'] - exit['latch_started_elapsed_ms'] <= 1000 and
             exit['latch_exit_uptime_ms'] >= fault['target_release_uptime_ms'])
        need(exit['native_playing'] is True and exit['native_position_ms'] > 3540)
        need(ack['transport_state'] == 'PAUSED' and ack['native_playing'] is False and
             ack['published_clock']['rate'] == 0 and
             entry['native_player_identity'] == exit['native_player_identity'] == ack['native_player_identity'])
        need(request['mode'] == resumed['mode'] == 'PLAYING' and request['window_focus'] is True and
             resumed['window_focus'] is True and paused['mode'] == after['mode'] == 'PAUSED')
        need(resumed['transport_state'] == 'PLAYING' and resumed['published_clock']['rate'] > 0)
        need(request['session_identity'] == paused['session_identity'] == after['session_identity'] == resumed['session_identity'])
        for observation in (request, paused, after, resumed):
            need(integer(observation['session_identity']) and observation['session_identity'] != 0)
            need(all(integer(observation[key]) and observation[key] >= 0 for key in ('uptime_ms', 'system_nanos')))
            clock(observation['published_clock'])
            need(number(observation['published_position_seconds']) and
                 0 <= observation['published_position_seconds'] <= 10)
            need(observation['judgement'] == 'PENDING' and observation['note_seconds'] == 3.30 and
                 integer(observation['score']) and observation['score'] == 0 and
                 integer(observation['strays']) and observation['strays'] == 0 and
                 number(observation['watermark_seconds']))
            # TapGame.advance uses subtraction and expires only strictly beyond window + epsilon.
            # A pending note beyond that boundary is inconsistent evidence, not a preserved note.
            need(observation['watermark_seconds'] - 3.30 <= 0.14 + 1e-9)
        need(after['watermark_seconds'] == paused['watermark_seconds'] and
             resumed['watermark_seconds'] > after['watermark_seconds'])
        need(ack['uptime_ms'] <= report['resume_tap']['event_uptime_ms'] <= resumed['uptime_ms'])
        need(integer(resumed['frame_time_ns']) and 0 <= resumed['frame_time_ns'] <= resumed['system_nanos'])
        chart = report['fixture']['chart']
        need(chart['durationSeconds'] == 10 and chart['difficulty'] == 'NORMAL' and
             chart['algorithmVersion'] == 'pause-boundary-fixture-v1' and
             chart['notes'] == [{'timeSeconds': 3.30, 'lane': 0, 'stage': 0},
                                {'timeSeconds': 4.50, 'lane': 1, 'stage': 0}])
        return True
    except (KeyError, TypeError, ValueError, OverflowError, AttributeError):
        return False
