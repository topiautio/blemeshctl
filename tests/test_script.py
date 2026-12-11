from __future__ import annotations

import asyncio
import io
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import AsyncMock, patch

from blemeshctl.cli import build_parser, run
from blemeshctl.daemon import DaemonError
from blemeshctl.protocol import (
    COMMAND_ON_OFF,
    COMMAND_RGB,
    COMMAND_WHITE,
    TelinkProtocolError,
    on_parameters,
    rgb_parameters,
)
from blemeshctl.script import (
    MAX_NESTING_DEPTH,
    MAX_REPEAT_COUNT,
    MAX_VARIABLES,
    RAINBOW_COLORS,
    Delay,
    LightCommand,
    Loop,
    Rainbow,
    ScriptError,
    ScriptRandom,
    execute_script,
    load_script,
    parse_script,
)


ADDRESS = "A4:C1:38:93:1B:72"


class ScriptParserTests(unittest.TestCase):
    def test_shipped_rgb_cycle_is_a_valid_endless_loop(self) -> None:
        path = Path(__file__).parents[1] / "examples" / "rgb-cycle.blemesh"
        program = load_script(path)

        self.assertEqual(len(program), 2)
        self.assertIsInstance(program[0], LightCommand)
        self.assertEqual(program[0].parameters, on_parameters())
        self.assertIsInstance(program[1], Loop)
        loop = program[1]
        self.assertIsNone(loop.count)
        self.assertEqual(
            [step.parameters for step in loop.body if isinstance(step, LightCommand)],
            [
                rgb_parameters(255, 0, 0, 100),
                rgb_parameters(0, 255, 0, 100),
                rgb_parameters(0, 0, 255, 100),
            ],
        )
        self.assertEqual([step.seconds for step in loop.body if isinstance(step, Delay)], [1.0, 1.0, 1.0])

    def test_shipped_rainbow_is_saturated_and_contains_no_white(self) -> None:
        path = Path(__file__).parents[1] / "examples" / "rainbow.blemesh"
        program = load_script(path)

        self.assertEqual(len(program), 2)
        self.assertIsInstance(program[1], Loop)
        self.assertEqual(program[1].body, (Rainbow(10, 0.1),))
        self.assertEqual(len(RAINBOW_COLORS), 1530)
        self.assertEqual(len(set(RAINBOW_COLORS)), 1530)
        self.assertEqual(RAINBOW_COLORS[0], (255, 0, 0))
        self.assertEqual(RAINBOW_COLORS[-1], (255, 0, 1))
        self.assertTrue(all(max(color) == 255 and min(color) == 0 for color in RAINBOW_COLORS))
        self.assertNotIn((255, 255, 255), RAINBOW_COLORS)

    def test_accepts_comments_crlf_hash_colours_and_finite_repeat(self) -> None:
        program = parse_script(
            "# A comment\r\non\r\nrepeat 2:\r\n  color #00ff00 65\r\n  wait 250ms",
            "scene.blemesh",
        )

        self.assertEqual(len(program), 2)
        self.assertIsInstance(program[1], Loop)
        repeat = program[1]
        self.assertEqual(repeat.count, 2)
        self.assertEqual(repeat.body[0].parameters, rgb_parameters(0, 255, 0, 65))
        self.assertEqual(repeat.body[1], Delay(5, 0.25))

    def test_white_takes_an_optional_brightness_and_ignores_an_old_temperature(self) -> None:
        # Shared with android/app/src/test/.../BleMeshScriptTest.kt.
        cases = {
            "white": ("white, brightness 100", "6400000000ff0000"),
            "white 60": ("white, brightness 60", "3c00000000ff0000"),
            "white 2700K": ("white, brightness 100", "6400000000ff0000"),
            "white 5000k 60": ("white, brightness 60", "3c00000000ff0000"),
            "white 99999999999K 1": ("white, brightness 1", "0100000000ff0000"),
        }
        for text, (description, parameters) in cases.items():
            with self.subTest(text=text):
                (command,) = parse_script(text)
                self.assertIsInstance(command, LightCommand)
                self.assertEqual(command.opcode, COMMAND_WHITE)
                self.assertEqual(command.description, description)
                self.assertEqual(command.parameters.hex(), parameters)

    def test_rejects_invalid_scripts_with_a_source_line(self) -> None:
        cases = {
            "color ff0000\nunknown": "unknown instruction",
            "color ff0000\n  wait 1s": "unexpected indentation",
            "loop:\n  color ff0000": "endless loop needs at least one wait",
            "repeat 0:\n  color ff0000": "repeat count must be a positive integer",
            "color gg0000": "only hexadecimal digits",
            "wait 0": "wait must be a positive, finite duration",
            "rainbow 0": "wait must be a positive, finite duration",
            "white 60 2700K": "white takes an optional brightness",
            "white 2700K 60 1": "white takes an optional brightness",
            "white 27O0K": "whole kelvin",
            "white K": "whole kelvin",
            "white 4600K 0": "brightness must be from 1 through 100",
            "white bright": "brightness must be an integer",
        }
        for text, expected in cases.items():
            with self.subTest(text=text), self.assertRaisesRegex(
                ScriptError, rf"bad\.blemesh(?::\d+)?: .*{expected}"
            ):
                parse_script(text, "bad.blemesh")


class ScriptExecutorTests(unittest.TestCase):
    def test_execute_rainbow_visits_every_saturated_hue(self) -> None:
        program = parse_script("rainbow 100ms", "rainbow.blemesh")
        sent: list[LightCommand] = []
        waited: list[Delay] = []

        async def send(command: LightCommand) -> None:
            sent.append(command)

        async def wait(delay: Delay) -> None:
            waited.append(delay)

        asyncio.run(execute_script(program, send_command=send, wait=wait))

        self.assertEqual(len(sent), 1530)
        self.assertEqual([command.parameters for command in sent], [
            rgb_parameters(red, green, blue, 100) for red, green, blue in RAINBOW_COLORS
        ])
        self.assertTrue(sent[0].report)
        self.assertTrue(all(not command.report for command in sent[1:]))
        self.assertEqual(waited, [Delay(1, 0.1, report=False)] * 1530)

    def test_execute_script_runs_a_finite_repeat_in_order(self) -> None:
        program = parse_script(
            "repeat 2:\n  color ff0000\n  wait 0.25\n  color 0000ff",
            "repeat.blemesh",
        )
        sent: list[bytes] = []
        waited: list[float] = []

        async def send(command: LightCommand) -> None:
            sent.append(command.parameters)

        async def wait(delay: Delay) -> None:
            waited.append(delay.seconds)

        asyncio.run(execute_script(program, send_command=send, wait=wait))

        self.assertEqual(
            sent,
            [
                rgb_parameters(255, 0, 0, 100),
                rgb_parameters(0, 0, 255, 100),
                rgb_parameters(255, 0, 0, 100),
                rgb_parameters(0, 0, 255, 100),
            ],
        )
        self.assertEqual(waited, [0.25, 0.25])

    def test_execute_script_does_not_retry_after_a_send_failure(self) -> None:
        program = parse_script("color ff0000\nwait 1s\ncolor 0000ff", "failure.blemesh")
        sent: list[bytes] = []

        async def send(command: LightCommand) -> None:
            sent.append(command.parameters)
            raise RuntimeError("connection dropped")

        async def wait(delay: Delay) -> None:
            self.fail(f"unexpected wait: {delay}")

        with self.assertRaisesRegex(RuntimeError, "connection dropped"):
            asyncio.run(execute_script(program, send_command=send, wait=wait))

        self.assertEqual(sent, [rgb_parameters(255, 0, 0, 100)])


class ScriptCliTests(unittest.TestCase):
    def test_scripts_wait_by_default_but_regular_commands_are_fail_fast(self) -> None:
        script_arguments = build_parser().parse_args(["script", "scene.blemesh"])
        command_arguments = build_parser().parse_args(["on"])

        self.assertTrue(script_arguments.wait_for_connection)
        self.assertFalse(command_arguments.wait_for_connection)

    def test_wait_for_connection_retries_a_missing_light(self) -> None:
        arguments = build_parser().parse_args(
            ["color", "00ff00", "--address", ADDRESS, "--wait-for-connection"]
        )
        socket_path = Path("/tmp/blemeshctl-wait-test.sock")
        request = AsyncMock(
            side_effect=[
                DaemonError(
                    f"{ADDRESS} was not advertising as a compatible Telink light", retryable=True
                ),
                {"address": ADDRESS, "mesh_address": 0x67, "reused": False, "idle_timeout": 60.0},
            ]
        )
        sleep = AsyncMock()
        output = io.StringIO()
        with (
            patch("blemeshctl.cli.socket_path_for_address", return_value=socket_path),
            patch("blemeshctl.cli.request_daemon", new=request),
            patch("blemeshctl.cli.asyncio.sleep", new=sleep),
            redirect_stdout(output),
        ):
            result = asyncio.run(run(arguments))

        self.assertEqual(result, 0)
        self.assertEqual(request.await_count, 2)
        sleep.assert_awaited_once_with(1.0)
        self.assertIn("Waiting for A4:C1:38:93:1B:72", output.getvalue())

    def test_wait_for_connection_does_not_repeat_unknown_command_outcome(self) -> None:
        arguments = build_parser().parse_args(
            ["color", "00ff00", "--address", ADDRESS, "--wait-for-connection"]
        )
        request = AsyncMock(
            side_effect=DaemonError("Bluetooth connection dropped; command outcome is unknown, retry manually")
        )
        sleep = AsyncMock()
        with (
            patch("blemeshctl.cli.request_daemon", new=request),
            patch("blemeshctl.cli.asyncio.sleep", new=sleep),
        ):
            with self.assertRaisesRegex(DaemonError, "command outcome is unknown"):
                asyncio.run(run(arguments))

        request.assert_awaited_once()
        sleep.assert_not_awaited()

    def test_regular_color_command_keeps_accepting_hash_rgb(self) -> None:
        arguments = build_parser().parse_args(["color", "#00ff00", "--address", ADDRESS])
        socket_path = Path("/tmp/blemeshctl-color-test.sock")
        request = AsyncMock(
            return_value={"address": ADDRESS, "mesh_address": 0x67, "reused": False, "idle_timeout": 60.0}
        )
        with (
            patch("blemeshctl.cli.socket_path_for_address", return_value=socket_path),
            patch("blemeshctl.cli.request_daemon", new=request),
            redirect_stdout(io.StringIO()),
        ):
            result = asyncio.run(run(arguments))

        self.assertEqual(result, 0)
        self.assertEqual(request.await_args.args[0]["opcode"], COMMAND_RGB)
        self.assertEqual(
            request.await_args.args[0]["parameters"], rgb_parameters(0, 255, 0, 100).hex()
        )

    def test_regular_white_command_sends_white_parameters(self) -> None:
        arguments = build_parser().parse_args(
            ["white", "--brightness", "60", "--address", ADDRESS]
        )
        socket_path = Path("/tmp/blemeshctl-white-test.sock")
        request = AsyncMock(
            return_value={"address": ADDRESS, "mesh_address": 0x67, "reused": False, "idle_timeout": 60.0}
        )
        with (
            patch("blemeshctl.cli.socket_path_for_address", return_value=socket_path),
            patch("blemeshctl.cli.request_daemon", new=request),
            redirect_stdout(io.StringIO()) as output,
        ):
            result = asyncio.run(run(arguments))

        self.assertEqual(result, 0)
        self.assertEqual(request.await_args.args[0]["opcode"], COMMAND_WHITE)
        self.assertEqual(request.await_args.args[0]["parameters"], "3c00000000ff0000")
        self.assertIn("white, brightness 60 command sent", output.getvalue())

    def test_white_command_defaults_to_full_brightness(self) -> None:
        arguments = build_parser().parse_args(["white", "--address", ADDRESS])
        request = AsyncMock(
            return_value={"address": ADDRESS, "mesh_address": 0x67, "reused": False, "idle_timeout": 60.0}
        )
        with (
            patch("blemeshctl.cli.socket_path_for_address", return_value=Path("/tmp/blemeshctl-white-test.sock")),
            patch("blemeshctl.cli.request_daemon", new=request),
            redirect_stdout(io.StringIO()),
        ):
            asyncio.run(run(arguments))

        self.assertEqual(request.await_args.args[0]["parameters"], "6400000000ff0000")

    def test_white_no_longer_takes_a_temperature(self) -> None:
        with redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            build_parser().parse_args(["white", "--temperature", "2700", "--address", ADDRESS])

    def test_out_of_range_white_command_makes_no_daemon_request(self) -> None:
        arguments = build_parser().parse_args(["white", "--brightness", "101", "--address", ADDRESS])
        request = AsyncMock()
        with (
            patch("blemeshctl.cli.socket_path_for_address", return_value=Path("/tmp/blemeshctl-white-test.sock")),
            patch("blemeshctl.cli.request_daemon", new=request),
            self.assertRaisesRegex(TelinkProtocolError, "brightness must be from 1 through 100"),
        ):
            asyncio.run(run(arguments))

        request.assert_not_awaited()

    def test_script_sends_commands_sequentially_to_the_same_daemon(self) -> None:
        content = """on
repeat 1:
  color ff0000
  wait 0.25
  color 00ff00
  wait 0.25
  color 0000ff
"""
        with tempfile.TemporaryDirectory() as temporary_directory:
            path = Path(temporary_directory) / "scene.blemesh"
            path.write_text(content, encoding="utf-8")
            arguments = build_parser().parse_args(["script", str(path), "--address", ADDRESS])
            socket_path = Path("/tmp/blemeshctl-script-test.sock")
            request = AsyncMock(
                side_effect=[
                    {"address": ADDRESS, "mesh_address": 0x67, "reused": False, "idle_timeout": 60.0},
                    {"address": ADDRESS, "mesh_address": 0x67, "reused": True, "idle_timeout": 60.0},
                    {"address": ADDRESS, "mesh_address": 0x67, "reused": True, "idle_timeout": 60.0},
                    {"address": ADDRESS, "mesh_address": 0x67, "reused": True, "idle_timeout": 60.0},
                ]
            )
            sleep = AsyncMock()
            with (
                patch("blemeshctl.cli.socket_path_for_address", return_value=socket_path),
                patch("blemeshctl.cli.request_daemon", new=request),
                patch("blemeshctl.cli.asyncio.sleep", new=sleep),
                redirect_stdout(io.StringIO()),
            ):
                result = asyncio.run(run(arguments))

        self.assertEqual(result, 0)
        self.assertEqual(
            [call.args[0]["opcode"] for call in request.await_args_list],
            [COMMAND_ON_OFF, COMMAND_RGB, COMMAND_RGB, COMMAND_RGB],
        )
        self.assertEqual(
            [call.args[0]["parameters"] for call in request.await_args_list],
            [
                on_parameters().hex(),
                rgb_parameters(255, 0, 0, 100).hex(),
                rgb_parameters(0, 255, 0, 100).hex(),
                rgb_parameters(0, 0, 255, 100).hex(),
            ],
        )
        for call in request.await_args_list:
            payload = call.args[0]
            self.assertEqual(payload["address"], ADDRESS)
            self.assertEqual(payload["mesh_name"], "BleMesh")
            self.assertEqual(payload["password"], "mesh123")
            self.assertEqual(call.kwargs["socket_path"], socket_path)
        self.assertEqual([call.args[0] for call in sleep.await_args_list], [0.25, 0.25])

    def test_invalid_script_makes_no_daemon_request(self) -> None:
        with tempfile.TemporaryDirectory() as temporary_directory:
            path = Path(temporary_directory) / "broken.blemesh"
            path.write_text("color ff0000\nnot-a-command\n", encoding="utf-8")
            arguments = build_parser().parse_args(["script", str(path), "--address", ADDRESS])
            request = AsyncMock()
            with patch("blemeshctl.cli.request_daemon", new=request):
                with self.assertRaisesRegex(ScriptError, r"broken\.blemesh:2: unknown instruction"):
                    asyncio.run(run(arguments))

        request.assert_not_awaited()


class ExtendedScriptLanguageTests(unittest.TestCase):
    def test_all_shipped_examples_parse_and_execute_with_seed_and_max_runtime(self) -> None:
        examples_dir = Path(__file__).parents[1] / "examples"
        files = sorted(examples_dir.glob("*.blemesh"))
        self.assertGreaterEqual(len(files), 7)
        for path in files:
            with self.subTest(example=path.name):
                program = load_script(path)
                sent: list[LightCommand] = []
                now = 0.0

                async def send(cmd: LightCommand) -> None:
                    sent.append(cmd)

                async def wait(delay: Delay) -> None:
                    nonlocal now
                    now += delay.seconds

                rng = ScriptRandom(42)
                asyncio.run(
                    execute_script(
                        program,
                        send_command=send,
                        wait=wait,
                        random_int=rng.next_int,
                        monotonic=lambda: now,
                        max_runtime_seconds=2.0,
                    )
                )
                self.assertGreater(len(sent), 0)

    def test_variables_and_arithmetic_golden_vectors(self) -> None:
        # Shared with BleMeshScriptTest.kt
        text = "\n".join(
            [
                "set b = 20",
                "set b = $b + 30",
                "set b = $b * 2",
                "set b = $b - 40",
                "set b = $b / 3",
                "set rem = $b % 7",
                "set n = 2",
                "set c = #123456",
                "set d = 250ms",
                "repeat $n:",
                "  color $c $b",
                "  wait $d",
                "white $rem",
            ]
        )
        program = parse_script(text, "vars.blemesh")
        sent: list[str] = []
        waited: list[float] = []

        async def send(cmd: LightCommand) -> None:
            sent.append(cmd.parameters.hex())

        async def wait(delay: Delay) -> None:
            waited.append(delay.seconds)

        asyncio.run(execute_script(program, send_command=send, wait=wait))

        self.assertEqual(
            sent,
            [
                rgb_parameters(0x12, 0x34, 0x56, 20).hex(),
                rgb_parameters(0x12, 0x34, 0x56, 20).hex(),
                "0600000000ff0000",
            ],
        )
        self.assertEqual(waited, [0.25, 0.25])

    def test_seeded_random_matches_cross_platform_vectors(self) -> None:
        # Shared with BleMeshScriptTest.kt using ScriptRandom(12345)
        text = "\n".join(
            [
                "set c = random ff0000..ff8040",
                "set b = random 20..80",
                "set w = random 100ms..500ms",
                "color $c $b",
                "wait $w",
                "color random 50",
                "white random 10..20",
            ]
        )
        program = parse_script(text, "random.blemesh")
        sent: list[str] = []
        waited: list[float] = []

        async def send(cmd: LightCommand) -> None:
            sent.append(cmd.parameters.hex())

        async def wait(delay: Delay) -> None:
            waited.append(delay.seconds)

        rng = ScriptRandom(12345)
        asyncio.run(execute_script(program, send_command=send, wait=wait, random_int=rng.next_int))

        # Verify deterministic PRNG sequence values directly (r=255..255 has span 1, no draw)
        verify = ScriptRandom(12345)
        g = 0 + verify.next_int(0x80 + 1)
        b = 0 + verify.next_int(0x40 + 1)
        bright = 20 + verify.next_int(61)
        wait_ms = 100 + verify.next_int(401)
        rc = RAINBOW_COLORS[verify.next_int(len(RAINBOW_COLORS))]
        wb = 10 + verify.next_int(11)

        self.assertEqual(
            sent,
            [
                rgb_parameters(255, g, b, bright).hex(),
                rgb_parameters(*rc, 50).hex(),
                f"{wb:02x}00000000ff0000",
            ],
        )
        self.assertEqual(waited, [wait_ms / 1000.0])

    def test_fade_forms_produce_expected_steps_and_waits(self) -> None:
        # Explicit color-to-color fade over 1s (5 intervals @ 200ms)
        prog1 = parse_script("fade ff0000 10 to 00ff00 90 over 1s", "fade1.blemesh")
        sent1: list[str] = []
        waits1: list[float] = []

        async def send1(cmd: LightCommand) -> None:
            sent1.append(cmd.parameters.hex())

        async def wait1(delay: Delay) -> None:
            waits1.append(delay.seconds)

        asyncio.run(execute_script(prog1, send_command=send1, wait=wait1))
        self.assertEqual(
            sent1,
            [
                rgb_parameters(255, 0, 0, 10).hex(),
                rgb_parameters(204, 51, 0, 26).hex(),
                rgb_parameters(153, 102, 0, 42).hex(),
                rgb_parameters(102, 153, 0, 58).hex(),
                rgb_parameters(51, 204, 0, 74).hex(),
                rgb_parameters(0, 255, 0, 90).hex(),
            ],
        )
        self.assertEqual(waits1, [0.2, 0.2, 0.2, 0.2, 0.2])

        # Implicit brightness fade after prior color command, plus fade to off
        prog2 = parse_script("color 00aaff 20\nfade brightness 80 over 600ms\nfade white 60 to off over 600ms")
        sent2: list[tuple[int, str]] = []
        waits2: list[float] = []

        async def send2(cmd: LightCommand) -> None:
            sent2.append((cmd.opcode, cmd.parameters.hex()))

        async def wait2(delay: Delay) -> None:
            waits2.append(delay.seconds)

        asyncio.run(execute_script(prog2, send_command=send2, wait=wait2))
        self.assertEqual(
            sent2,
            [
                (COMMAND_RGB, rgb_parameters(0, 0xAA, 0xFF, 20).hex()),
                (COMMAND_RGB, rgb_parameters(0, 0xAA, 0xFF, 40).hex()),
                (COMMAND_RGB, rgb_parameters(0, 0xAA, 0xFF, 60).hex()),
                (COMMAND_RGB, rgb_parameters(0, 0xAA, 0xFF, 80).hex()),
                (COMMAND_WHITE, "3c00000000ff0000"),
                (COMMAND_WHITE, "1f00000000ff0000"),
                (COMMAND_WHITE, "0100000000ff0000"),
                (COMMAND_ON_OFF, "000000"),
            ],
        )
        self.assertEqual(waits2, [0.2, 0.2, 0.2, 0.2, 0.2, 0.2])

    def test_wait_until_uses_clock_and_chunks_sleep(self) -> None:
        program = parse_script("on\nwait until 07:00\noff", "until.blemesh")
        # 2026-06-15 06:58:55 local time -> 65 seconds before 07:00
        from datetime import datetime

        start = datetime(2026, 6, 15, 6, 58, 55).timestamp()
        now = start
        waits: list[tuple[float, bool]] = []
        sent: list[str] = []

        async def send(cmd: LightCommand) -> None:
            sent.append(cmd.description)

        async def wait(delay: Delay) -> None:
            nonlocal now
            waits.append((delay.seconds, delay.report))
            now += delay.seconds

        asyncio.run(execute_script(program, send_command=send, wait=wait, clock=lambda: now))
        self.assertEqual(sent, ["on", "off"])
        self.assertEqual(waits, [(30.0, True), (30.0, False), (5.0, False)])

    def test_loop_containing_fade_or_wait_until_is_allowed(self) -> None:
        parse_script("loop:\n  fade ff0000 to 0000ff over 1s", "ok1.blemesh")
        parse_script("loop:\n  on\n  wait until 07:00", "ok2.blemesh")

    def test_safety_limits_and_validation_errors(self) -> None:
        deep = "".join("  " * i + "repeat 1:\n" for i in range(MAX_NESTING_DEPTH + 1)) + "  " * (MAX_NESTING_DEPTH + 1) + "on\n"
        with self.assertRaisesRegex(ScriptError, f"at most {MAX_NESTING_DEPTH} levels deep"):
            parse_script(deep, "deep.blemesh")

        many_vars = "".join(f"set v{i} = {i}\n" for i in range(MAX_VARIABLES + 1)) + "on\n"
        with self.assertRaisesRegex(ScriptError, f"at most {MAX_VARIABLES} variables"):
            parse_script(many_vars, "vars.blemesh")

        with self.assertRaisesRegex(ScriptError, f"at most {MAX_REPEAT_COUNT}"):
            parse_script(f"repeat {MAX_REPEAT_COUNT + 1}:\n  on", "bigrepeat.blemesh")

        bad_cases = {
            "fade brightness 50 over 1s": "requires an earlier color, white, rainbow, or fade",
            "color $missing": "unknown variable",
            "set x = 5\ncolor $x": "expected color",
            "set x = 1 / 0\non": "division by zero",
            "set loop = 1\non": "is reserved",
            "wait until 25:00\non": "24-hour HH:MM",
            "color random 10..20": "RGB..RGB",
        }
        for text, expected in bad_cases.items():
            with self.subTest(text=text), self.assertRaisesRegex(ScriptError, expected):
                parse_script(text, "err.blemesh")

    def test_cli_script_max_runtime_option(self) -> None:
        with tempfile.TemporaryDirectory() as temporary_directory:
            path = Path(temporary_directory) / "loop.blemesh"
            path.write_text("loop:\n  on\n  wait 1s\n", encoding="utf-8")
            arguments = build_parser().parse_args(
                ["script", str(path), "--address", ADDRESS, "--max-runtime", "1.5s"]
            )
            request = AsyncMock(
                return_value={"address": ADDRESS, "mesh_address": 0x67, "reused": False, "idle_timeout": 60.0}
            )
            now = 0.0

            async def fake_sleep(seconds: float) -> None:
                nonlocal now
                now += seconds

            with (
                patch("blemeshctl.cli.socket_path_for_address", return_value=Path("/tmp/blemeshctl-maxrt.sock")),
                patch("blemeshctl.cli.request_daemon", new=request),
                patch("blemeshctl.cli.asyncio.sleep", new=fake_sleep),
                patch("blemeshctl.script.time.monotonic", side_effect=lambda: now),
                redirect_stdout(io.StringIO()),
            ):
                result = asyncio.run(run(arguments))

        self.assertEqual(result, 0)
        self.assertEqual(request.await_count, 2)


if __name__ == "__main__":
    unittest.main()
