"""Generate shell completion scripts for bash, zsh, and fish from the CLI parser."""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from pathlib import Path

from .protocol import NAMED_COLORS

SUPPORTED_SHELLS = ("bash", "zsh", "fish")
FLASH_COLOR_NAMES = tuple(NAMED_COLORS)


@dataclass(frozen=True)
class OptionSpec:
    """One command-line option extracted from an ``argparse.ArgumentParser``."""

    flags: tuple[str, ...]
    takes_value: bool
    choices: tuple[str, ...]
    metavar: str
    dest: str
    help: str


@dataclass(frozen=True)
class PositionalSpec:
    """One positional argument extracted from an ``argparse.ArgumentParser``."""

    name: str
    choices: tuple[str, ...]
    is_file: bool
    help: str


@dataclass(frozen=True)
class CommandSpec:
    """A command or subcommand tree node extracted from an ``ArgumentParser``."""

    path: tuple[str, ...]
    name: str
    help: str
    options: tuple[OptionSpec, ...]
    positionals: tuple[PositionalSpec, ...]
    subcommands: dict[str, "CommandSpec"]


def _clean_help(text: str | None) -> str:
    if not text or text is argparse.SUPPRESS:
        return ""
    return " ".join(text.split())


def _option_takes_value(action: argparse.Action) -> bool:
    if isinstance(
        action,
        (
            argparse._HelpAction,
            argparse._VersionAction,
            argparse._StoreTrueAction,
            argparse._StoreFalseAction,
            argparse._StoreConstAction,
            argparse._CountAction,
            argparse.BooleanOptionalAction,
        ),
    ):
        return False
    return action.nargs != 0


def extract_command_spec(
    parser: argparse.ArgumentParser,
    *,
    path: tuple[str, ...] = (),
    name: str = "blemeshctl",
    help_text: str = "",
) -> CommandSpec:
    """Walk ``parser`` and return a normalized tree of commands, options, and positionals."""

    options: list[OptionSpec] = []
    positionals: list[PositionalSpec] = []
    subcommands: dict[str, CommandSpec] = {}
    subcommand_help: dict[str, str] = {}

    for action in parser._actions:
        if action.help is argparse.SUPPRESS:
            continue
        if isinstance(action, argparse._SubParsersAction):
            for choice_action in getattr(action, "_choices_actions", ()):
                subcommand_help[choice_action.dest] = _clean_help(choice_action.help)
            for sub_name, sub_parser in action.choices.items():
                subcommands[sub_name] = extract_command_spec(
                    sub_parser,
                    path=(*path, sub_name),
                    name=sub_name,
                    help_text=subcommand_help.get(sub_name, _clean_help(sub_parser.description)),
                )
            continue

        choices = tuple(str(choice) for choice in action.choices) if action.choices else ()
        if action.option_strings:
            metavar = action.metavar if isinstance(action.metavar, str) else action.dest.upper()
            options.append(
                OptionSpec(
                    flags=tuple(action.option_strings),
                    takes_value=_option_takes_value(action),
                    choices=choices,
                    metavar=metavar,
                    dest=action.dest,
                    help=_clean_help(action.help),
                )
            )
        else:
            positionals.append(
                PositionalSpec(
                    name=action.dest,
                    choices=choices,
                    is_file=action.type is Path,
                    help=_clean_help(action.help),
                )
            )

    return CommandSpec(
        path=path,
        name=name,
        help=help_text,
        options=tuple(options),
        positionals=tuple(positionals),
        subcommands=subcommands,
    )


def _walk_commands(spec: CommandSpec) -> list[CommandSpec]:
    result = [spec]
    for child in spec.subcommands.values():
        result.extend(_walk_commands(child))
    return result


def _value_kind_for_option(option: OptionSpec) -> str | None:
    if "--light" in option.flags:
        return "light"
    if "--from-file" in option.flags or "--from-image" in option.flags:
        return "file"
    if "--to" in option.flags:
        return "fade_to"
    return None


def _value_kind_for_positional(path: tuple[str, ...], positional: PositionalSpec) -> str | None:
    if positional.is_file:
        return "file"
    if path == ("flash",) and positional.name == "color":
        return "flash_color"
    if path == ("alias", "remove") and positional.name == "name":
        return "alias"
    if path == ("group", "remove") and positional.name == "name":
        return "group"
    if path == ("group", "add") and positional.name == "members":
        return "alias"
    if path in (("scene", "apply"), ("scene", "show"), ("scene", "delete")) and positional.name == "name":
        return "scene"
    if path == ("timers", "cancel") and positional.name == "id":
        return "timer"
    return None


def _bash_quote(text: str) -> str:
    return "'" + text.replace("'", "'\\''") + "'"


def render_bash(parser: argparse.ArgumentParser) -> str:
    """Return a bash completion script for ``blemeshctl``."""

    root = extract_command_spec(parser)
    all_specs = _walk_commands(root)

    value_flags = sorted(
        {
            flag
            for spec in all_specs
            for option in spec.options
            if option.takes_value
            for flag in option.flags
        }
    )
    subcommand_parents = {
        " ".join(spec.path): " ".join(spec.subcommands)
        for spec in all_specs
        if spec.subcommands
    }

    lines: list[str] = [
        "# bash completion for blemeshctl (generated by 'blemeshctl completions bash')",
        "",
        "_blemeshctl_aliases() {",
        "    blemeshctl alias list 2>/dev/null | awk '$0 !~ /^No / { print $1 }'",
        "}",
        "",
        "_blemeshctl_groups() {",
        "    blemeshctl group list 2>/dev/null | awk '$0 !~ /^No / { print $1 }'",
        "}",
        "",
        "_blemeshctl_lights() {",
        "    _blemeshctl_aliases",
        "    _blemeshctl_groups",
        "}",
        "",
        "_blemeshctl_scenes() {",
        "    blemeshctl scene list 2>/dev/null | awk '$0 !~ /^No / { print $1 }'",
        "}",
        "",
        "_blemeshctl_timers() {",
        "    blemeshctl timers list 2>/dev/null | awk '/^[0-9a-f]{6} / { print $1 }'",
        "}",
        "",
        "_blemeshctl_completions() {",
        "    local cur prev word path='' pos=0 skip=0 i",
        "    COMPREPLY=()",
        '    cur="${COMP_WORDS[COMP_CWORD]}"',
        '    prev="${COMP_WORDS[COMP_CWORD-1]}"',
        "",
        "    for ((i = 1; i < COMP_CWORD; i++)); do",
        '        word="${COMP_WORDS[i]}"',
        "        if ((skip)); then",
        "            skip=0",
        "            continue",
        "        fi",
        '        case "$word" in',
        f"            {'|'.join(value_flags)})",
        "                skip=1",
        "                continue",
        "                ;;",
        "            -*)",
        "                continue",
        "                ;;",
        "        esac",
        '        case "$path" in',
    ]

    for parent_path, children in subcommand_parents.items():
        child_pattern = "|".join(children.split())
        next_path = '$word' if not parent_path else f'{parent_path} $word'
        lines.extend(
            [
                f"            {_bash_quote(parent_path)})",
                '                case "$word" in',
                f"                    {child_pattern})",
                f'                        path="{next_path}"',
                "                        pos=0",
                "                        continue",
                "                        ;;",
                "                esac",
                "                ;;",
            ]
        )

    lines.extend(
        [
            "        esac",
            "        ((pos++))",
            "    done",
            "",
            '    case "$prev" in',
            "        --light)",
            '            COMPREPLY=($(compgen -W "$(_blemeshctl_lights)" -- "$cur"))',
            "            return 0",
            "            ;;",
            "        --from-file|--from-image)",
            '            COMPREPLY=($(compgen -f -- "$cur"))',
            "            return 0",
            "            ;;",
            "        --to)",
            '            COMPREPLY=($(compgen -W "off" -- "$cur"))',
            "            return 0",
            "            ;;",
            f"        {'|'.join(flag for flag in value_flags if flag not in ('--light', '--from-file', '--from-image', '--to'))})",
            "            return 0",
            "            ;;",
            "    esac",
            "",
            '    if [[ "$cur" == -* ]]; then',
            '        case "$path" in',
        ]
    )

    for spec in all_specs:
        key = " ".join(spec.path)
        flags = " ".join(flag for option in spec.options for flag in option.flags)
        lines.extend(
            [
                f"            {_bash_quote(key)})",
                f'                COMPREPLY=($(compgen -W {_bash_quote(flags)} -- "$cur"))',
                "                return 0",
                "                ;;",
            ]
        )

    lines.extend(
        [
            "        esac",
            "        return 0",
            "    fi",
            "",
            '    case "$path" in',
        ]
    )

    for spec in all_specs:
        key = " ".join(spec.path)
        if spec.subcommands:
            words = " ".join(spec.subcommands)
            lines.extend(
                [
                    f"        {_bash_quote(key)})",
                    f'            COMPREPLY=($(compgen -W {_bash_quote(words)} -- "$cur"))',
                    "            return 0",
                    "            ;;",
                ]
            )
            continue
        if not spec.positionals:
            continue
        first_pos = spec.positionals[0]
        kind = _value_kind_for_positional(spec.path, first_pos)
        if first_pos.choices:
            words = " ".join(first_pos.choices)
            lines.extend(
                [
                    f"        {_bash_quote(key)})",
                    f'            COMPREPLY=($(compgen -W {_bash_quote(words)} -- "$cur"))',
                    "            return 0",
                    "            ;;",
                ]
            )
        elif kind == "file":
            lines.extend(
                [
                    f"        {_bash_quote(key)})",
                    '            COMPREPLY=($(compgen -f -- "$cur"))',
                    "            return 0",
                    "            ;;",
                ]
            )
        elif kind == "flash_color":
            colors = " ".join(FLASH_COLOR_NAMES)
            lines.extend(
                [
                    f"        {_bash_quote(key)})",
                    '            if ((pos == 0)); then',
                    f'                COMPREPLY=($(compgen -W {_bash_quote(colors)} -- "$cur"))',
                    "            fi",
                    "            return 0",
                    "            ;;",
                ]
            )
        elif kind in ("alias", "group", "scene", "timer"):
            helper = {
                "alias": "_blemeshctl_aliases",
                "group": "_blemeshctl_groups",
                "scene": "_blemeshctl_scenes",
                "timer": "_blemeshctl_timers",
            }[kind]
            lines.extend(
                [
                    f"        {_bash_quote(key)})",
                    f'            COMPREPLY=($(compgen -W "$({helper})" -- "$cur"))',
                    "            return 0",
                    "            ;;",
                ]
            )
        elif spec.path == ("group", "add"):
            lines.extend(
                [
                    f"        {_bash_quote(key)})",
                    "            if ((pos >= 1)); then",
                    '                COMPREPLY=($(compgen -W "$(_blemeshctl_aliases)" -- "$cur"))',
                    "            fi",
                    "            return 0",
                    "            ;;",
                ]
            )

    lines.extend(
        [
            "    esac",
            "}",
            "",
            "complete -F _blemeshctl_completions blemeshctl",
            "",
        ]
    )
    return "\n".join(lines)


def _zsh_escape(text: str) -> str:
    return (
        text.replace("\\", "\\\\")
        .replace("'", "'\\''")
        .replace("[", "\\[")
        .replace("]", "\\]")
        .replace(":", "\\:")
    )


def _zsh_func_name(path: tuple[str, ...]) -> str:
    if not path:
        return "_blemeshctl"
    safe = "_".join(part.replace("-", "_") for part in path)
    return f"_blemeshctl_{safe}"


def _zsh_option_specs(options: tuple[OptionSpec, ...]) -> list[str]:
    entries: list[str] = []
    for option in options:
        help_text = _zsh_escape(option.help)
        value_suffix = ""
        if option.takes_value:
            kind = _value_kind_for_option(option)
            if kind == "light":
                action = "_blemeshctl_complete_lights"
            elif kind == "file":
                action = "_files"
            elif kind == "fade_to":
                action = "(off)"
            elif option.choices:
                action = "(" + " ".join(option.choices) + ")"
            else:
                action = " "
            value_suffix = f":{_zsh_escape(option.metavar)}:{action}"
        for flag in option.flags:
            entries.append(f"'{flag}[{help_text}]{value_suffix}'")
    return entries


def _zsh_positional_specs(spec: CommandSpec) -> list[str]:
    entries: list[str] = []
    for index, pos in enumerate(spec.positionals, start=1):
        kind = _value_kind_for_positional(spec.path, pos)
        prefix = "*" if spec.path == ("group", "add") and pos.name == "members" else str(index)
        label = _zsh_escape(pos.help or pos.name)
        if pos.choices:
            action = "(" + " ".join(pos.choices) + ")"
        elif kind == "file":
            action = "_files"
        elif kind == "flash_color":
            action = "(" + " ".join(FLASH_COLOR_NAMES) + ")"
        elif kind == "alias":
            action = "_blemeshctl_complete_aliases"
        elif kind == "group":
            action = "_blemeshctl_complete_groups"
        elif kind == "scene":
            action = "_blemeshctl_complete_scenes"
        elif kind == "timer":
            action = "_blemeshctl_complete_timers"
        else:
            action = " "
        entries.append(f"'{prefix}:{label}:{action}'")
    return entries


def _render_zsh_command(spec: CommandSpec) -> list[str]:
    func = _zsh_func_name(spec.path)
    lines: list[str] = [f"{func}() {{"]
    if spec.subcommands:
        lines.append("    local context state state_descr line")
        lines.append("    typeset -A opt_args")
        lines.append("    local -a commands")
        lines.append("    commands=(")
        for sub_name, sub_spec in spec.subcommands.items():
            lines.append(f"        '{sub_name}:{_zsh_escape(sub_spec.help)}'")
        lines.append("    )")
        arg_entries = _zsh_option_specs(spec.options) + [
            "'1:command:->command'",
            "'*::arg:->args'",
        ]
        lines.append("    _arguments -C \\")
        for idx, entry in enumerate(arg_entries):
            suffix = " \\" if idx + 1 < len(arg_entries) else ""
            lines.append(f"        {entry}{suffix}")
        lines.append('    case "$state" in')
        lines.append("        command)")
        lines.append("            _describe -t commands 'blemeshctl command' commands")
        lines.append("            ;;")
        lines.append("        args)")
        lines.append('            case "$line[1]" in')
        for sub_name, sub_spec in spec.subcommands.items():
            lines.append(f"                {sub_name})")
            lines.append(f"                    {_zsh_func_name(sub_spec.path)}")
            lines.append("                    ;;")
        lines.append("            esac")
        lines.append("            ;;")
        lines.append("    esac")
    else:
        arg_entries = _zsh_option_specs(spec.options) + _zsh_positional_specs(spec)
        if arg_entries:
            lines.append("    _arguments \\")
            for idx, entry in enumerate(arg_entries):
                suffix = " \\" if idx + 1 < len(arg_entries) else ""
                lines.append(f"        {entry}{suffix}")
        else:
            lines.append("    return 0")
    lines.append("}")
    return lines


def render_zsh(parser: argparse.ArgumentParser) -> str:
    """Return a zsh completion script for ``blemeshctl``."""

    root = extract_command_spec(parser)
    all_specs = _walk_commands(root)

    lines: list[str] = [
        "#compdef blemeshctl",
        "# zsh completion for blemeshctl (generated by 'blemeshctl completions zsh')",
        "",
        "_blemeshctl_complete_aliases() {",
        "    local -a items",
        '    items=(${(f)"$(blemeshctl alias list 2>/dev/null | awk \'$0 !~ /^No / { print $1 }\')"})',
        "    items=(${items:#})",
        "    (( ${#items} )) && _describe -t aliases 'alias' items",
        "}",
        "",
        "_blemeshctl_complete_groups() {",
        "    local -a items",
        '    items=(${(f)"$(blemeshctl group list 2>/dev/null | awk \'$0 !~ /^No / { print $1 }\')"})',
        "    items=(${items:#})",
        "    (( ${#items} )) && _describe -t groups 'group' items",
        "}",
        "",
        "_blemeshctl_complete_lights() {",
        "    local -a items",
        '    items=(${(f)"$({ blemeshctl alias list 2>/dev/null; blemeshctl group list 2>/dev/null; } | awk \'$0 !~ /^No / { print $1 }\')"})',
        "    items=(${items:#})",
        "    (( ${#items} )) && _describe -t lights 'light' items",
        "}",
        "",
        "_blemeshctl_complete_scenes() {",
        "    local -a items",
        '    items=(${(f)"$(blemeshctl scene list 2>/dev/null | awk \'$0 !~ /^No / { print $1 }\')"})',
        "    items=(${items:#})",
        "    (( ${#items} )) && _describe -t scenes 'scene' items",
        "}",
        "",
        "_blemeshctl_complete_timers() {",
        "    local -a items",
        '    items=(${(f)"$(blemeshctl timers list 2>/dev/null | awk \'/^[0-9a-f]{6} / { print $1 }\')"})',
        "    items=(${items:#})",
        "    (( ${#items} )) && _describe -t timers 'timer id' items",
        "}",
        "",
    ]

    for spec in reversed(all_specs):
        lines.extend(_render_zsh_command(spec))
        lines.append("")

    lines.extend(
        [
            'if [[ "$funcstack[1]" == "_blemeshctl" ]]; then',
            '    _blemeshctl "$@"',
            "elif (( $+functions[compdef] )); then",
            "    compdef _blemeshctl blemeshctl",
            "fi",
            "",
        ]
    )
    return "\n".join(lines)


def _fish_quote(text: str) -> str:
    escaped = text.replace("\\", "\\\\").replace("'", "\\'")
    return f"'{escaped}'"


def _fish_condition(path: tuple[str, ...], root: CommandSpec) -> str:
    if not path:
        return "__fish_use_subcommand"
    if len(path) == 1:
        spec = root.subcommands[path[0]]
        if spec.subcommands:
            subs = " ".join(spec.subcommands)
            return f"__fish_seen_subcommand_from {path[0]}; and not __fish_seen_subcommand_from {subs}"
        return f"__fish_seen_subcommand_from {path[0]}"
    return "; and ".join(f"__fish_seen_subcommand_from {part}" for part in path)


def render_fish(parser: argparse.ArgumentParser) -> str:
    """Return a fish completion script for ``blemeshctl``."""

    root = extract_command_spec(parser)
    all_specs = _walk_commands(root)

    lines: list[str] = [
        "# fish completion for blemeshctl (generated by 'blemeshctl completions fish')",
        "",
        "function __blemeshctl_aliases",
        "    blemeshctl alias list 2>/dev/null | string match -rv '^No ' | string replace -r '\\s+.*$' ''",
        "end",
        "",
        "function __blemeshctl_groups",
        "    blemeshctl group list 2>/dev/null | string match -rv '^No ' | string replace -r '\\s+.*$' ''",
        "end",
        "",
        "function __blemeshctl_lights",
        "    __blemeshctl_aliases",
        "    __blemeshctl_groups",
        "end",
        "",
        "function __blemeshctl_scenes",
        "    blemeshctl scene list 2>/dev/null | string match -rv '^No '",
        "end",
        "",
        "function __blemeshctl_timers",
        "    blemeshctl timers list 2>/dev/null | string match -r '^[0-9a-f]{6}\\b'",
        "end",
        "",
        "complete -c blemeshctl -f",
        "",
    ]

    for spec in all_specs:
        cond = _fish_condition(spec.path, root)
        if spec.subcommands:
            for sub_name, sub_spec in spec.subcommands.items():
                desc = f" -d {_fish_quote(sub_spec.help)}" if sub_spec.help else ""
                lines.append(f"complete -c blemeshctl -n {_fish_quote(cond)} -a {sub_name}{desc}")

        for option in spec.options:
            for flag in option.flags:
                if flag.startswith("--"):
                    flag_part = f"-l {flag[2:]}"
                elif flag.startswith("-") and len(flag) == 2:
                    flag_part = f"-s {flag[1:]}"
                else:
                    continue
                extra = ""
                if option.takes_value:
                    kind = _value_kind_for_option(option)
                    if kind == "file":
                        extra = " -r -F"
                    elif kind == "light":
                        extra = " -r -a '(__blemeshctl_lights)'"
                    elif kind == "fade_to":
                        extra = " -r -a 'off'"
                    elif option.choices:
                        extra = f" -r -a {_fish_quote(' '.join(option.choices))}"
                    else:
                        extra = " -r"
                desc = f" -d {_fish_quote(option.help)}" if option.help else ""
                lines.append(f"complete -c blemeshctl -n {_fish_quote(cond)} {flag_part}{extra}{desc}")

        for pos in spec.positionals:
            kind = _value_kind_for_positional(spec.path, pos)
            if pos.choices:
                lines.append(
                    f"complete -c blemeshctl -n {_fish_quote(cond)} -a {_fish_quote(' '.join(pos.choices))}"
                )
            elif kind == "file":
                lines.append(f"complete -c blemeshctl -n {_fish_quote(cond)} -F")
            elif kind == "flash_color":
                lines.append(
                    f"complete -c blemeshctl -n {_fish_quote(cond)} -a {_fish_quote(' '.join(FLASH_COLOR_NAMES))}"
                )
            elif kind == "alias":
                lines.append(f"complete -c blemeshctl -n {_fish_quote(cond)} -a '(__blemeshctl_aliases)'")
            elif kind == "group":
                lines.append(f"complete -c blemeshctl -n {_fish_quote(cond)} -a '(__blemeshctl_groups)'")
            elif kind == "scene":
                lines.append(f"complete -c blemeshctl -n {_fish_quote(cond)} -a '(__blemeshctl_scenes)'")
            elif kind == "timer":
                lines.append(f"complete -c blemeshctl -n {_fish_quote(cond)} -a '(__blemeshctl_timers)'")

    lines.append("")
    return "\n".join(lines)


def render_completions(shell: str, parser: argparse.ArgumentParser) -> str:
    """Return a shell completion script for ``shell`` (``bash``, ``zsh``, or ``fish``)."""

    if shell == "bash":
        return render_bash(parser)
    if shell == "zsh":
        return render_zsh(parser)
    if shell == "fish":
        return render_fish(parser)
    raise ValueError(f"unsupported shell {shell!r}; expected one of {', '.join(SUPPORTED_SHELLS)}")
