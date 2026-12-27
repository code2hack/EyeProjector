#!/usr/bin/env python3
"""Pair the actual Phone and receiver wake paths on host-only Android and RFCOMM models."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import zipfile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--output-dir', type=Path, required=True)
parser.add_argument('--deps', type=Path, required=True, help='Isolated Kotlin, JUnit and BouncyCastle jars')
parser.add_argument('--helpers-jar', type=Path, required=True, help='Closed receiver helpers from activation/run.py --retained')
args = parser.parse_args()
suite = Path(__file__).resolve().parent
root = suite.parents[3]
out = args.output_dir.resolve()
out.mkdir(parents=True, exist_ok=False)
protocol = root / 'protocol/src/main/kotlin/com/code2hack/eyeprojector/protocol'
phone = root / 'directhost/src/main/kotlin/com/code2hack/eyeprojector/directhost'
glasses = root / 'directrg/src/main/kotlin/com/code2hack/eyeprojector/directrg'
test = root / 'directrg/src/test/kotlin'
files = sorted(p for p in protocol.glob('*.kt') if p.name not in ['PairingPanel.kt', 'LanPairing.kt'])
files += [phone / n for n in ['PhoneBluetoothWake.kt', 'StreamWakeDelivery.kt', 'input/PhoneHidOriginal.kt',
                               'input/PhoneHidRoute.kt', 'ProjectionVideoPower.kt', 'PhoneSessionController.kt',
                               'SessionController.kt', 'SessionAttemptStore.kt', 'ProjectionDisplayState.kt',
                               'adb/PhoneAdbRequests.kt', 'UserControls.kt']]
files += sorted((phone / 'activation').glob('*.kt'))
files += [root / 'directhost/src/test/mode-routing/doubles' / n for n in ['Binder.kt', 'InputBinder.kt']]
files += [glasses / (n + '.kt') for n in [
    'ReceiverBluetoothWake', 'ReceiverWake', 'ReceiverActivationStore', 'ReceiverSessionOwner',
    'PairedSessionClient', 'SessionAttachment', 'ProjectionSession', 'RetainedVideoOutput',
    'OrderedControlDispatcher', 'LatestHeadPointer', 'SurfaceDecoder', 'VideoReadiness', 'SessionStatusWriter',
]]
files += sorted(p for p in (test / 'android').rglob('*.kt') if p.name not in ['Log.kt', 'Handler.kt'])
files += sorted((test / 'org/json').glob('*.kt'))
files += [root / 'directhost/src/test/adapter/doubles/Annotation.kt', suite.parent / 'wake/doubles/Power.kt']
files += sorted(suite.rglob('*.kt'))

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

snapshots = []
for path in files:
    copy = out / 'source' / path.relative_to(root)
    copy.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(path, copy)
    snapshots.append(copy)

# Use the same retained receiver helpers as the existing media checks. All wake and control
# code is compiled fresh and the old ReceiverWake and host Android boundaries are excluded.
helpers = out / 'helpers.jar'
with zipfile.ZipFile(args.helpers_jar) as old, zipfile.ZipFile(helpers, 'w') as new:
    for name in old.namelist():
        if name.startswith('android/') or name.startswith('com/code2hack/eyeprojector/protocol/'):
            continue
        if name.split('/')[-1].startswith(('ReceiverWake', 'ReceiverActivity')):
            continue
        if name.endswith(('.class', '.kotlin_module')):
            new.writestr(name, old.read(name))

deps = sorted(args.deps.resolve().glob('*.jar'))
cp = os.pathsep.join(map(str, deps))
testcp = cp + os.pathsep + str(helpers)
jar = out / 'tests.jar'
commands = {
    'compile': ['java', '-Xmx2g', '-cp', cp, 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                '-no-stdlib', '-no-reflect', '-jvm-target', '17', '-classpath', testcp,
                '-Xfriend-paths=' + str(helpers), '-d', str(jar)] + list(map(str, snapshots)),
    'run': ['java', '-cp', str(jar) + os.pathsep + testcp, 'org.junit.runner.JUnitCore',
            'com.code2hack.eyeprojector.directrg.BluetoothWakeTest',
            'com.code2hack.eyeprojector.directhost.PhoneWakeTest'],
}
result = {
    'head': subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip(),
    'status': subprocess.check_output(['git', 'status', '--short'], text=True),
    'sources': {str(p.relative_to(out)): sha(p) for p in snapshots},
    'dependencies': {str(p): sha(p) for p in deps + [args.helpers_jar, helpers]},
    'commands': commands,
    'scope': 'Phone activation/controller, receiver writer/owner and paired RFCOMM on host JVM. Android, Binder, backend and LAN boundaries modeled. No hardware evidence.',
}
for phase, command in commands.items():
    log = out / (phase + '.log')
    with log.open('w') as stream:
        run = subprocess.run(command, cwd=out, stdout=stream, stderr=subprocess.STDOUT, timeout=90)
    result[phase + 'Exit'] = run.returncode
    result[phase + 'LogSha'] = sha(log)
    (out / 'result.json').write_text(json.dumps(result, indent=2))
    print(log.read_text()[-4000:])
    if run.returncode:
        sys.exit(run.returncode)
