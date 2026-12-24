import unittest

from pause_boundary_validation import complete_pause_report


TOKEN = 'a' * 32


def fixture():
    # Independently specified queue gap: request 3.0s, actual pause 3.7s,
    # then a hypothetical corrected resume at 3.0s preserving the 3.30s note.
    def clock(at_ms, media_seconds, rate):
        return dict(epoch=1, media_seconds=media_seconds, system_nanos=at_ms * 1_000_000,
                    sampled_nanos=at_ms * 1_000_000, rate=rate)

    def game(at_ms, watermark, mode, media_seconds, rate):
        return dict(mode=mode, window_focus=True, session_identity=17,
                    judgement='PENDING', note_seconds=3.30, score=0, strays=0,
                    uptime_ms=at_ms, system_nanos=at_ms * 1_000_000,
                    transport_state='PLAYING' if rate else 'PAUSED',
                    published_position_seconds=media_seconds,
                    published_clock=clock(at_ms, media_seconds, rate), watermark_seconds=watermark)

    def native(at_ms, position_ms, playing):
        return dict(native_player_identity=31, native_playing=playing,
                    transport_state='PLAYING' if playing else 'PAUSED', native_position_ms=position_ms,
                    uptime_ms=at_ms, system_nanos=at_ms * 1_000_000,
                    timestamp_read_begin_ns=at_ms * 1_000_000,
                    snapshot_finished_system_nanos=at_ms * 1_000_000 + 1,
                    published_clock=clock(at_ms, position_ms / 1000, 1 if playing else 0))

    request = game(3000, 2.8, 'PLAYING', 3.0, 1)
    request['pause_tap'] = dict(event_uptime_ms=3000, system_nanos=3_000_000_000)
    paused = game(3000, 2.8, 'PAUSED', 3.0, 1)
    paused['paused_at_uptime_ms'] = 3000
    after = game(3700, 2.8, 'PAUSED', 3.7, 0)
    resumed = game(6800, 2.9, 'PLAYING', 3.0, 1)
    resumed['frame_time_ns'] = 6_800_000_000
    return dict(schema_version=1, owner_token=TOKEN, status='passed',
        fixture_song_id='12345678-1234-4234-8234-123456789012', preconditions_proven=True,
        paused_note_preserved=True, pending_note_preserved=True,
        cleanup={key: True for key in ('worker_gate_released', 'resume_observer_removed',
            'activities_audio_workers_closed', 'lifecycle_removed', 'calibration_restored',
            'owned_records_removed', 'owned_fixture_removed')},
        gate_entry=dict(native(2950, 2950, True), native_timestamp=dict(
            anchor_media_us=2_950_000, anchor_system_ns=2_950_000_000, rate=1.0)),
        gate_exit=dict(native(3700, 3700, True), latch_released_explicitly=True,
            latch_started_elapsed_ms=2950, latch_exit_elapsed_ms=3700, latch_exit_uptime_ms=3700),
        pause_ack=native(3700, 3700, False),
        pause_request=request, ui_paused=paused, paused_after_ack=after, first_resumed_advance=resumed,
        resume_tap=dict(event_uptime_ms=3701, system_nanos=3_701_000_000),
        request_anchor_projection=dict(ui_callback_delay_ms=0, at_tap_seconds=3.0),
        fault_injection=dict(target_after_ui_paused_ms=700, hard_wait_limit_ms=1000, target_release_uptime_ms=3700),
        fixture={'chart': dict(durationSeconds=10, difficulty='NORMAL', algorithmVersion='pause-boundary-fixture-v1',
            notes=[dict(timeSeconds=3.3, lane=0, stage=0), dict(timeSeconds=4.5, lane=1, stage=0)])})


class PauseBoundaryValidationTest(unittest.TestCase):
    def test_measured_gap_and_preserved_note_are_accepted(self):
        self.assertTrue(complete_pause_report(fixture(), {'report.json': {}}, TOKEN))

    def test_native_bug_cannot_become_a_pass_through_success_flags(self):
        report = fixture()
        report['first_resumed_advance'].update(judgement='MISS', watermark_seconds=3.6)
        self.assertFalse(complete_pause_report(report, {'report.json': {}}, TOKEN))

    def test_impossible_pending_note_and_stopped_resumed_clock_are_rejected(self):
        report = fixture()
        report['first_resumed_advance']['watermark_seconds'] = 3.6
        self.assertFalse(complete_pause_report(report, {'report.json': {}}, TOKEN))
        for field, value in [('transport_state', 'PAUSED'), ('published_clock', {
                'epoch': 1, 'media_seconds': 3.0, 'system_nanos': 6_800_000_000,
                'sampled_nanos': 6_800_000_000, 'rate': 0})]:
            report = fixture(); report['first_resumed_advance'][field] = value
            self.assertFalse(complete_pause_report(report, {'report.json': {}}, TOKEN))

    def test_pending_expiry_uses_the_same_strict_boundary_as_tap_game(self):
        for watermark, expected in [(3.44, True), (3.4400000005, True), (3.440000002, False)]:
            with self.subTest(watermark=watermark):
                report = fixture(); report['first_resumed_advance']['watermark_seconds'] = watermark
                self.assertEqual(expected, complete_pause_report(report, {'report.json': {}}, TOKEN))

    def test_native_positions_and_identities_must_be_real_measured_numbers(self):
        for position in (float('inf'), float('nan'), True, '3700', 3700.0, 10001):
            report = fixture(); report['gate_exit']['native_position_ms'] = position
            self.assertFalse(complete_pause_report(report, {'report.json': {}}, TOKEN))
        for identity in (None, 0, True, '31', 31.0):
            report = fixture()
            for key in ('gate_entry', 'gate_exit', 'pause_ack'):
                report[key]['native_player_identity'] = identity
            self.assertFalse(complete_pause_report(report, {'report.json': {}}, TOKEN))
        report = fixture()
        for key in ('gate_entry', 'gate_exit', 'pause_ack'):
            report[key]['native_player_identity'] = -31
        self.assertTrue(complete_pause_report(report, {'report.json': {}}, TOKEN))

    def test_integer_times_finite_clocks_and_resume_after_ack_are_required(self):
        for observation, key, invalid in [('pause_request', 'uptime_ms', 3000.0),
                ('gate_exit', 'latch_exit_uptime_ms', 3700.0),
                ('gate_entry', 'system_nanos', True),
                ('first_resumed_advance', 'session_identity', None),
                ('first_resumed_advance', 'frame_time_ns', 6_800_000_000.0),
                ('first_resumed_advance', 'published_position_seconds', float('nan'))]:
            report = fixture(); report[observation][key] = invalid
            self.assertFalse(complete_pause_report(report, {'report.json': {}}, TOKEN))
        report = fixture(); report['gate_entry']['native_timestamp']['anchor_media_us'] = 2_950_000.0
        self.assertFalse(complete_pause_report(report, {'report.json': {}}, TOKEN))
        report = fixture(); report['first_resumed_advance']['published_clock']['rate'] = float('inf')
        self.assertFalse(complete_pause_report(report, {'report.json': {}}, TOKEN))
        report = fixture(); report['resume_tap']['event_uptime_ms'] = 3699
        self.assertFalse(complete_pause_report(report, {'report.json': {}}, TOKEN))

    def test_missing_gap_or_first_actual_advance_is_rejected(self):
        for key, changes in [('gate_exit', {'native_position_ms': 3300}),
                ('gate_exit', {'latch_released_explicitly': False}),
                ('gate_exit', {'latch_exit_elapsed_ms': 4000}),
                ('first_resumed_advance', {'watermark_seconds': 2.8}),
                ('first_resumed_advance', {'session_identity': 18}),
                ('request_anchor_projection', {'at_tap_seconds': 2.9})]:
            with self.subTest(key=key, changes=changes):
                report = fixture(); report[key].update(changes)
                self.assertFalse(complete_pause_report(report, {'report.json': {}}, TOKEN))

    def test_failure_inconclusive_cleanup_and_stale_identity_fail_closed(self):
        for changes in [dict(status='failed'), dict(status='inconclusive'),
                dict(preconditions_proven=False), dict(owner_token='b' * 32), dict(error='late worker')]:
            report = fixture(); report.update(changes)
            self.assertFalse(complete_pause_report(report, {'report.json': {}}, TOKEN))
        report = fixture(); report['cleanup']['owned_fixture_removed'] = False
        self.assertFalse(complete_pause_report(report, {'report.json': {}}, TOKEN))
        self.assertFalse(complete_pause_report(fixture(), {'report.json': {}, 'audio.wav': {}}, TOKEN))


if __name__ == '__main__':
    unittest.main()
