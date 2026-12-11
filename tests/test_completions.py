from __future__ import annotations

import asyncio
import io
import shutil
import subprocess
import unittest
from contextlib import redirect_stdout

from blemeshctl.cli import EXIT_OK, build_parser, run
from blemeshctl.completions import (
    FLASH_COLOR_NAMES,
    SUPPORTED_SHELLS,
    extract_command_spec,
    render_completions,
)


class CompletionsTests(unittest.TestCase):
    def test_extract_covers_all_top_level_and_nested_commands(self) -> None:
        spec = extract_command_spec(build_parser())
        self.assertTrue(
            {
                "scan",
                "on",
                "off",
                "color",
                "white",
                "flash",
                "script",
                "fade",
                "sunrise",
                "circadian",
                "serve",
                "ambient",
                "audio",
                "alias",
                "group",
                "scene",
                "timers",
                "state",
                "probe-state",
                "doctor",
                "daemon",
                "completions",
            }
            <= set(spec.subcommands)
        )
        self.assertEqual(set(spec.subcommands["daemon"].subcommands), {"status", "stop"})
        self.assertIn("--json", {f for opt in spec.subcommands["scan"].options for f in opt.flags})
        self.assertIn("--from-image", {f for opt in spec.subcommands["color"].options for f in opt.flags})
        self.assertIn("--max-runtime", {f for opt in spec.subcommands["script"].options for f in opt.flags})
        self.assertIn("--json", {f for opt in spec.subcommands["daemon"].subcommands["status"].options for f in opt.flags})
        self.assertNotIn("--json", {f for opt in spec.subcommands["daemon"].subcommands["stop"].options for f in opt.flags})

    def test_cli_prints_completion_script_for_each_supported_shell(self) -> None:
        parser = build_parser()
        for shell in SUPPORTED_SHELLS:
            with self.subTest(shell=shell):
                stdout = io.StringIO()
                arguments = parser.parse_args(["completions", shell])
                with redirect_stdout(stdout):
                    code = asyncio.run(run(arguments))
                self.assertEqual(code, EXIT_OK)
                output = stdout.getvalue()
                self.assertIn("blemeshctl", output)
                self.assertIn("flash", output)
                self.assertIn("-l json" if shell == "fish" else "--json", output)
                for color in FLASH_COLOR_NAMES:
                    self.assertIn(color, output)

    def test_unsupported_shell_is_rejected(self) -> None:
        with self.assertRaises(ValueError):
            render_completions("powershell", build_parser())
        with self.assertRaises(SystemExit) as raised:
            build_parser().parse_args(["completions", "powershell"])
        self.assertEqual(raised.exception.code, 2)

    def test_zsh_has_no_duplicate_function_definitions(self) -> None:
        script = render_completions("zsh", build_parser())
        functions = [line.split("(", 1)[0] for line in script.splitlines() if line.startswith("_blemeshctl") and "()" in line]
        self.assertEqual(len(functions), len(set(functions)))
        self.assertIn("_blemeshctl_timers", functions)
        self.assertIn("_blemeshctl_complete_timers", functions)

    def test_generated_scripts_pass_shell_syntax_checks(self) -> None:
        parser = build_parser()
        for shell in SUPPORTED_SHELLS:
            executable = shutil.which(shell)
            if executable is None:
                continue
            with self.subTest(shell=shell):
                script = render_completions(shell, parser)
                result = subprocess.run(
                    [executable, "-n"],
                    input=script,
                    text=True,
                    capture_output=True,
                    check=False,
                )
                self.assertEqual(result.returncode, 0, msg=result.stderr)

    def test_bash_completion_scopes_options_by_subcommand(self) -> None:
        bash = shutil.which("bash")
        if bash is None:
            self.skipTest("bash not available")
        script = render_completions("bash", build_parser())
        probe = (
            script
            + "\n"
            + 'COMP_WORDS=(blemeshctl daemon status --); COMP_CWORD=3; _blemeshctl_completions; echo "STATUS:${COMPREPLY[*]}"\n'
            + 'COMP_WORDS=(blemeshctl daemon stop --); COMP_CWORD=3; _blemeshctl_completions; echo "STOP:${COMPREPLY[*]}"\n'
            + 'COMP_WORDS=(blemeshctl flash ""); COMP_CWORD=2; _blemeshctl_completions; echo "FLASH:${COMPREPLY[*]}"\n'
        )
        result = subprocess.run([bash, "-c", probe], text=True, capture_output=True, check=True)
        lines = dict(line.split(":", 1) for line in result.stdout.splitlines() if ":" in line)
        self.assertIn("--json", lines["STATUS"].split())
        self.assertNotIn("--json", lines["STOP"].split())
        self.assertIn("red", lines["FLASH"].split())
        self.assertIn("--from-image)", script)


if __name__ == "__main__":
    unittest.main()
