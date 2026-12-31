"""Run Loom from a fresh private source snapshot without changing checkout permissions."""
import argparse
import os
import xml.etree.ElementTree as ET
from pathlib import Path
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--offline', action='store_true')
    parser.add_argument('--compare-jar', action='store_true', help='Require identical standalone and isolated JARs')
    args = parser.parse_args()
    os.umask(0o077)
    with tempfile.TemporaryDirectory(prefix='.blindstone-tests-', dir=Path.home()) as directory:
        work = Path(directory)
        for name in ('gradle', 'src', 'scripts'):
            shutil.copytree(ROOT/name, work/name, ignore=shutil.ignore_patterns('__pycache__'))
        for name in ('gradlew', 'settings.gradle', 'gradle.properties', 'build.gradle', '.gitignore'):
            shutil.copyfile(ROOT/name, work/name)
        # Only adjust the temporary snapshot. Original files and old reports are untouched.
        for item in work.rglob('*'):
            item.chmod(0o700 if item.is_dir() or os.access(item, os.X_OK) else 0o600)
        (work/'gradlew').chmod(0o700)
        cmd = ['./gradlew', '--no-daemon', '--max-workers=2']
        if args.offline:
            cmd.append('--offline')
        result = subprocess.run([*cmd, 'build', 'runGametest'], cwd=work)
        report = ROOT/'build'/'isolated'/work.name.lstrip(".")
        report.mkdir(parents=True)
        for pattern in ('gametest-results.xml', 'gametest/*.json', 'gametest/logs/latest.log',
                        'gametest/guard-*/guard.log', 'gametest/guard-*/trace.*', 'libs/*.jar'):
            for path in (work/'build').glob(pattern):
                target = report / path.relative_to(work/'build')
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(path, target)
        print('Evidence directory:', report)
        if result.returncode:
            return result.returncode
        xml = ET.parse(report / 'gametest-results.xml')
        if any(xml.findall('.//' + tag) for tag in ('failure', 'error', 'skipped')):
            raise SystemExit('Failed, errored or skipped GameTests')
        cases = {case.get('name') for case in xml.iter('testcase')}
        if not cases.issuperset({
                'blindstone_tests:blindstone_game_tests_delivered_masks_remain_frozen_across_tracking_changes',
                'blindstone_tests:packet_filter_game_tests_terrain_columns_remain_stable_across_invalidation',
                'blindstone_tests:playable_game_tests_redundant_public_refresh_keeps_explicit_sends_and_real_edits',
                'blindstone_tests:visibility_game_tests_immediate_ore_sight_rejects_occlusion_exhaustion_and_unloaded_chunks',
                'blindstone_tests:playable_game_tests_angled_mining_requires_an_open_sight_path_at_delivery',
                'blindstone_tests:playable_game_tests_first_break_after_teleport_rechecks_opening_before_room_delivery',
                'blindstone_tests:playable_game_tests_mining_acknowledgement_follows_only_fresh_published_break',
                'blindstone_tests:playable_game_tests_position_corrections_retain_only_settled_public_chunks',
                'blindstone_tests:packet_filter_game_tests_horizon_passes_match_direct_neighborhood_scan',
                'blindstone_tests:client_chunk_game_tests_concealed_workshop_matches_empty_room_and_solid_rock_across_seams',
                'blindstone_tests:filtered_light_game_tests_flat_roof_covers_dark_private_rooms_but_rejects_openings_and_emitters',
                'blindstone_tests:playable_game_tests_busy_overworld_leaves_time_for_nether_delivery',
                'blindstone_tests:playable_game_tests_cold_destination_waits_for_availability_before_publishing',
                'blindstone_tests:playable_game_tests_one_block_descent_switches_from_ore_only_to_interior_sight',
                'blindstone_tests:playable_game_tests_entering_water_reveals_nearby_water_without_publishing_sealed_air',
                'blindstone_tests:playable_game_tests_cold_mountain_ore_queue_acceptance',
                'blindstone_tests:playable_game_tests_matched_mountain_ore_queue_acceptance',
                'blindstone_tests:playable_game_tests_saturated_queue_retries_tracked_chunks_and_reloads',
                'blindstone_tests:playable_game_tests_hidden_fluid_changes_do_not_restart_initial_delivery',
                'blindstone_tests:playable_game_tests_neighbor_loads_and_new_sections_keep_body_safety_queued',
                'blindstone_tests:playable_game_tests_continuous_activity_does_not_starve_underground_joins_or_reveals',
                'blindstone_tests:playable_game_tests_fast_movement_does_not_restart_an_undelivered_chunk',
                'blindstone_tests:playable_game_tests_edits_to_queued_cells_relight_delivered_neighbors',
                'blindstone_tests:playable_game_tests_nonstop_visible_machinery_cannot_block_an_underground_join',
                'blindstone_tests:playable_game_tests_closed_door_revokes_traced_but_unsent_room',
                'blindstone_tests:visibility_game_tests_edits_no_ray_can_reach_never_change_sight',
                'blindstone_tests:filtered_light_game_tests_returning_viewers_never_match_light_from_before_an_edit',
                'blindstone_tests:packet_filter_game_tests_ordinary_edits_keep_cached_terrain_equal_to_afull_rescan',
                'blindstone_tests:playable_game_tests_lamp_added_after_dark_edit_is_lit',
                'blindstone_tests:playable_game_tests_slow_hosts_still_join_beside_nonstop_machinery',
                'blindstone_tests:playable_game_tests_slow_hosts_give_every_joiner_alighting_turn',
                'blindstone_tests:live_connection_game_tests_two_tcp_play_connections_decode_independent_filtered_updates_and_bundles'}):
            raise SystemExit('Required GameTest evidence missing')
        if args.compare_jar:
            jar, = [p for p in (report/'libs').glob('*.jar') if not p.name.endswith('-sources.jar')]
            if jar.read_bytes() != (ROOT/'build'/'libs'/jar.name).read_bytes():
                raise SystemExit('Production JAR differs from isolated build')
        return 0


if __name__ == '__main__':
    raise SystemExit(main())
