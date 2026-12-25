"""Offline tests for replay_trace.py: reading traces, the comparison, and the
run against a scripted device."""

import contextlib
import io
import unittest
from unittest import mock

import replay_trace as rt

SIMULATED = """\
t=-3\tbanner\tsign=2\t"Turn right onto Main"\tin=900m\tat=0m
t=-3\tspeak\t"In 900 meters, Turn right onto Main"
t=60\tspeak\t"In 400 meters, Turn right onto Main"
t=90\tspeak\t"Turn right onto Main"
t=95\tbanner\tsign=6 exit=2\t"At roundabout, take exit 2"\tin=500m\tat=905m
t=120\toff_route\tat=1200m
t=120\tspeak\t"Rerouting"
t=120\treroute_request
t=121\treroute\tat=1210m\tok=true
t=122\ton_route\tat=1220m
t=300\tarrive\tfrom_dest=12m
"""

DEVICE = """\
t=0\tstart\tdest=50.0,4.0
t=0\troute\t{}
t=0\tbanner\tsign=2\t"Turn right onto Main"\tin=900m\tat=0m
t=1\tspeak\t"In 900 meters, Turn right onto Main"
t=14\treplay_end
t=0\treplay
t=61\tspeak\t"In 400 meters, Turn right onto Main"
t=91\tspeak\t"Turn right onto Main"
t=95\tbanner\tsign=6 exit=2\t"At roundabout, take exit 2"\tin=480m\tat=20m
t=120\toff_route\tat=400m
t=120\tspeak\t"Rerouting"
t=120\treroute_request
t=121\treroute\tat=410m\tok=true
t=121\troute\t{}
t=121\ton_route\tat=0m
t=301\tarrive\tfrom_dest=12m
t=301\tend
"""


def differences(device, simulated=SIMULATED):
    return rt.report(rt.simulated_events(simulated), rt.device_events(device))


class CompareTest(unittest.TestCase):

    def test_the_same_drive_has_no_differences(self):
        count, text = differences(DEVICE)
        self.assertEqual(0, count, text)

    def test_a_missing_prompt_is_one_difference(self):
        device = DEVICE.replace('t=91\tspeak\t"Turn right onto Main"\n', "")
        count, text = differences(device)
        self.assertEqual(1, count, text)
        self.assertIn('- t=90\tspeak\t"Turn right onto Main"', text)

    def test_two_seconds_late_passes_and_three_does_not(self):
        self.assertEqual(0, differences(DEVICE.replace("t=91\tspeak", "t=92\tspeak"))[0])
        self.assertEqual(2, differences(DEVICE.replace("t=91\tspeak", "t=93\tspeak"))[0])

    def test_a_different_exit_number_is_reported(self):
        self.assertEqual(2, differences(DEVICE.replace("exit=2\t", "exit=3\t"))[0])

    def test_a_swapped_order_is_reported(self):
        device = DEVICE.replace('t=120\tspeak\t"Rerouting"\nt=120\treroute_request\n',
                                't=120\treroute_request\nt=120\tspeak\t"Rerouting"\n')
        self.assertEqual(2, differences(device)[0])

    def test_a_banner_showing_another_distance_is_reported(self):
        self.assertEqual(2, differences(DEVICE.replace("in=480m", "in=80m"))[0])

    def test_a_spoken_distance_may_round_the_other_way_but_not_disappear(self):
        self.assertEqual(0, differences(DEVICE.replace("In 400 meters", "In 300 meters"))[0])
        self.assertEqual(2, differences(DEVICE.replace("In 400 meters, ", ""))[0])

    def test_a_failed_reroute_is_not_a_successful_one(self):
        self.assertEqual(2, differences(DEVICE.replace("ok=true", "ok=false"))[0])

    def test_nothing_after_the_replay_counts(self):
        device = DEVICE.replace("t=301\tend\n", "t=301\treplay_end\nt=302\toff_route\tat=9m\n")
        self.assertEqual(0, differences(device)[0])

    def test_the_clock_readings_are_not_events(self):
        device = DEVICE.replace("t=61\t", "t=61\tfix\t61\t1800000061000\nt=61\t")
        self.assertEqual(0, differences(device)[0])

    def test_the_route_a_reroute_got_is_not_in_the_diff(self):
        device = DEVICE.replace("ok=true", 'ok=true\t{"points":[[50.0,4.0]]}')
        count, text = differences(device)
        self.assertEqual(0, count, text)
        self.assertNotIn("points", text)

    def test_an_accepted_route_that_is_never_shown_is_reported(self):
        # The simulator rides the route on the `reroute` line, so it leaves
        # "Off route"; the device that never took it over stays there.
        device = DEVICE.replace("ok=true\nt=121\troute\t{}\nt=121\ton_route\tat=0m\n", "ok=true\t{}\n")
        count, text = differences(device)
        self.assertEqual(1, count, text)
        self.assertIn("- t=122\ton_route", text)

    def test_guidance_that_missed_the_hold_is_noticed(self):
        self.assertFalse(rt.held_at_start(DEVICE))
        held = DEVICE.replace("t=14\treplay_end\n", "t=13\tfix\t13\t1800000000000\nt=14\treplay_end\n")
        self.assertTrue(rt.held_at_start(held))
        late = DEVICE.replace("t=0\treplay\n", "t=0\treplay\nt=0\tfix\t0\t1800000000000\n")
        self.assertFalse(rt.held_at_start(late))

    def test_a_trace_without_a_replay_is_refused(self):
        with self.assertRaises(rt.RunFailed):
            rt.device_events(DEVICE.replace("t=0\treplay\n", ""))


class FakeDevice(rt.Device):
    """Answers as the app does: armed on the second try, guidance once held,
    a finished trace once the route is armed."""

    def __init__(self):
        super().__init__(None)
        self.commands, self.files, self.armed = [], {}, None
        self.tries = 0

    def shell(self, command, data=None):
        self.commands.append(command)
        if "cat > files/" in command:
            self.files[command.split("files/")[1].rstrip("'")] = data
        elif "wc -l < files/" in command:
            return f"{len(self.files[command.split('files/')[1].rstrip(chr(39))].splitlines())}\n"
        elif "port_route nav-" in command:
            self.tries += 1
            if self.tries == 1:
                return 'Broadcast completed: result=0, data="not armed"\n'
            self.armed = command.split("port_route ")[1].split()[0]
            return 'Broadcast completed: result=0, data="armed"\n'
        elif "cat files/nav-trace" in command:
            return DEVICE if self.armed == "nav-route.txt" else DEVICE.split("t=14\t")[0]
        return ""


class RecordTest(unittest.TestCase):

    def test_holds_at_the_start_then_replays_to_the_route_end(self):
        device = FakeDevice()
        with mock.patch.object(rt.time, "sleep"), contextlib.redirect_stdout(io.StringIO()):
            trace = rt.record(device, ["4.1 50.1", "4.2 50.2"], "phone", 5)
        self.assertEqual(DEVICE, trace)
        self.assertEqual({"4.1 50.1"}, set(device.files["nav-hold.txt"].splitlines()))
        sent = "\n".join(device.commands)
        self.assertIn("--es nav_to 50.2,4.2", sent)
        self.assertLess(sent.index("nav-hold.txt --el"), sent.index("nav_to"))
        self.assertLess(sent.index("nav_to"), sent.rindex("am start"))
        # Reopening the app can stop the hold, so it is armed again after that.
        self.assertLess(sent.rindex("am start"), sent.rindex("port_route nav-hold.txt"))
        self.assertLess(sent.index("port_route nav-hold.txt"), sent.index("port_route nav-route.txt"))
        self.assertIn("port_route ''", device.commands[-1])


if __name__ == "__main__":
    unittest.main()
