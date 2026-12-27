"""Create an isolated Phone upgrade fixture using the v0.4.5 or history-v1 layout."""
import argparse
import struct
from pathlib import Path


def properties(path, values):
    path.write_text("".join(f"{key}={value}\n" for key, value in values.items()), encoding="ascii")


def utf(value):
    data = value.encode("ascii")
    return struct.pack(">H", len(data)) + data


def history(path, record):
    committed = struct.pack(">I", len(record)) + record
    path.write_bytes(committed + b"\x00\x00\x00\x10\x01")
    return len(committed)


def seed(directory, incremental, pending_stop, count):
    directory.mkdir(parents=True, exist_ok=False)
    activation = directory / "activation.properties"
    session = directory / "session-attempts.properties"
    desired = "false" if pending_stop else "true"
    head = dict(current="fixture-H", desired=desired, wake=73, attempt="fixture-A", owner="fixture-A",
                receiver="fixture-receiver", receiverSequence=0, goal="USABLE")
    core = dict(owner="fixture-A", baseline="fixture-base", stopUnresolved="false")
    if pending_stop:
        core["stopOwner"] = "fixture-A"
    feature_base = dict(attempts=count, triggers=2, aliases=0, canceled=1, consumedControls=0)
    feature_base.update({"t.0.id": "old-mapped", "t.0.h": "old-H", "t.0.a": "old-R1", "t.0.cancel": "true",
                         "t.1.id": "old-canceled", "t.1.a": "old-R2", "t.1.cancel": "true", "c.0": "old-H"})
    core_base = dict(count=count)
    for i in range(count):
        feature_base.update({f"a.{i}.id": f"old-A-{i}", f"a.{i}.h": f"old-H-{i}", f"a.{i}.base": f"base-{i}"})
        core_base.update({f"attempt.{i}.id": f"old-A-{i}", f"attempt.{i}.baseline": f"base-{i}",
                          f"attempt.{i}.retired": "true", f"attempt.{i}.canceled": "true"})
    if not incremental:
        feature_base.update({"attempts": count + 1, f"a.{count}.id": "fixture-A", f"a.{count}.h": "fixture-H",
                             f"a.{count}.base": "fixture-base", "triggers": 3, "t.2.id": "fixture-T",
                             "t.2.h": "fixture-H", "t.2.a": "fixture-R", "t.2.cancel": "false"})
        core_base.update({"count": count + 1, f"attempt.{count}.id": "fixture-R",
                          f"attempt.{count}.owner": "fixture-A", f"attempt.{count}.baseline": "fixture-base"})
        properties(activation, {**head, **feature_base})
        properties(session, {**core, **core_base})
        return
    properties(activation.with_suffix(".properties.base"), feature_base)
    properties(session.with_suffix(".properties.base"), core_base)
    one = struct.pack(">I", 1)
    empty = struct.pack(">I", 0)
    trigger = one + utf("fixture-T") + b"\x01\x01" + utf("fixture-H") + utf("fixture-R") + b"\x00"
    attempt = one + utf("fixture-A") + b"\x01" + utf("fixture-H") + utf("fixture-base")
    observed = one + utf("fixture-R") + b"\x01" + utf("fixture-base") + b"\x01" + utf("fixture-A") + bytes(3)
    head.update(attempts="history-v1", base="true",
                historyBytes=history(activation.with_suffix(".properties.history"), trigger + attempt + empty * 3))
    core.update(count="history-v1", base="true",
                historyBytes=history(session.with_suffix(".properties.history"), observed))
    properties(activation, head)
    properties(session, core)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--incremental", action="store_true")
    parser.add_argument("--pending-stop", action="store_true")
    parser.add_argument("--retired", type=int, default=45_000)
    options = parser.parse_args()
    seed(options.directory, options.incremental, options.pending_stop, options.retired)
