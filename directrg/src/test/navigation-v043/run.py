#!/usr/bin/env python3
"""Compile current navigation callers and input adapters with explicit host API boundaries."""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import subprocess

p = argparse.ArgumentParser(description=__doc__)
p.add_argument('--output-dir', type=Path, required=True)
a = p.parse_args()
suite = Path(__file__).resolve().parent
root = suite.parents[3]
out = a.output_dir.resolve()
out.mkdir(parents=True, exist_ok=False)
parser = root / 'directhost/src/test/hid/run.py'
spec = importlib.util.spec_from_file_location('blocks', parser)
blocks = importlib.util.module_from_spec(spec)
spec.loader.exec_module(blocks)
host = root / 'directhost/src/main/kotlin/com/code2hack/eyeprojector/directhost'
glass = root / 'directrg/src/main/kotlin/com/code2hack/eyeprojector/directrg'
protocol = root / 'protocol/src/main/kotlin/com/code2hack/eyeprojector/protocol'
activity = (glass / 'ReceiverActivity.kt').read_text()
session = (host / 'ShellMain.kt').read_text()
activity_names = ['dispatchNavigation', 'localControl', 'admitLocalControl', 'completedNavigation', 'contextualBack',
                  'remoteBack', 'showControlPanel', 'showControlPanelAdmitted', 'currentNavigation',
                  'contextualHomeAdmitted', 'contextualBackAdmitted', 'sleepGlassesAdmitted',
                  'exitToLauncher', 'exitToLauncherAdmitted', 'cancelOriginalOnExit', 'resize']
activity_blocks = [blocks.block(activity, rf'^    (?:private|internal) fun {name}\(') for name in activity_names]
activity_blocks += [blocks.block(activity, r'^    override fun onBackPressed\(')]
activity_blocks += [blocks.block(activity, r'^    private data class NavigationContext\(')]
activity_blocks += [re.search(r'^    private fun navigationContext\(\).*?root.width, root.height\)', activity, re.M | re.S).group()]
context = re.search(r'^    internal val projectionContext:.*$', activity, re.M).group()
phone_names = ['phoneNavigation', 'finishBack', 'receiveUserControl', 'commitUserControl', 'currentUserControl',
               'inputOperation', 'projectedInputOperation', 'receiveControl', 'phoneHidEdge', 'phoneHidStampedEdge',
               'scheduleInput', 'observeReceiverPower', 'currentProjectedInput']
phone_blocks = [blocks.block(session, rf'^    (?:private |override )?fun {name}\(') for name in phone_names]
phone_blocks += [re.search(r'^    private var backAfterInput:.*$', session, re.M).group()]
phone_blocks += [re.search(r'^    private var projectedInputEpoch:.*$', session, re.M).group()]
coordinate_router = re.search(r'^    private val coordinateInput\s*=.*?(?=^    private fun cancelOrdinaryInput)', session, re.M | re.S).group()
wire = [blocks.block(session, rf'^            Wire.{channel} -> ') for channel in
        ['NAVIGATE', 'TAP', 'SCROLL', 'HEAD_POINTER', 'RECEIVER_POWER', 'RECEIVER_USABILITY']]
generated_activity = out / 'ActivityNavigationBoundary.kt'
generated_activity.write_text((suite / 'ActivityBoundary.kt').read_text()
    .replace('// ACTUAL_CONTEXT', context).replace('// ACTUAL_ACTIVITY_METHODS', '\n'.join(activity_blocks)))
generated_phone = out / 'PhoneNavigationBoundary.kt'
generated_phone.write_text((suite / 'PhoneBoundary.kt').read_text()
    .replace('// ACTUAL_COORDINATE_ROUTER', coordinate_router)
    .replace('// ACTUAL_WIRE_INPUT', '\n'.join(wire)).replace('// ACTUAL_PHONE_METHODS', '\n'.join(phone_blocks)))
files = [generated_activity, generated_phone, suite / 'Framework.kt', suite / 'Scenarios.kt']
files += [suite.parent / 'kotlin/org/json/JSONObject.kt']
files += [suite.parent / 'native-swipe-navigation/doubles' / n for n in ['Annotation.kt', 'Build.kt']]
# ProjectionContext is the same explicit Binder-value boundary used by the maintained HID suite.
files += sorted((root / 'directhost/src/test/mode-routing/doubles').glob('*.kt'))
files += sorted((root / 'directhost/src/test/snapshot/transport/doubles').glob('*.kt'))
files += [glass / (n + '.kt') for n in ['ContextualNavigation', 'NativeSwipeNavigationInput', 'CompletedReceiverInput', 'InputRetirement', 'SessionPresentation']]
files += [host / (n + '.kt') for n in ['ProjectedAppLaunch', 'ProjectionDisplayState', 'OwnedRelease', 'PhoneTouchDispatcher', 'PlatformProjectionLaunch',
    'ProjectionVideoPower', 'SessionUsability', 'activation/snapshot/NativeSnapshotRegion', 'activation/snapshot/SnapshotWord',
    'input/PhoneInputMerger', 'input/CoordinateInputRouter', 'input/InputWork', 'anchor/position/CoordinateAnchorController', 'anchor/position/AnchorPositionStorage']]
files += [protocol / (n + '.kt') for n in ['Wire', 'PhoneInput', 'Touch', 'ReceiverUsability', 'CameraFeed', 'ActivationControl',
    'CoordinateAnchors', 'CoordinateMode', 'PhoneHidGestureRecognizer', 'ReceiverControlSource']]
files += [root / 'directhost/src/test/kotlin/com/code2hack/eyeprojector/directhost/ProjectedAppLaunchTest.kt']
files += [root / 'directhost/src/test/kotlin/com/code2hack/eyeprojector/directhost/ProjectionVideoPowerTest.kt']
cache = Path.home() / '.gradle/caches/modules-2/files-2.1'
coordinates = ['org.jetbrains.kotlin/kotlin-compiler-embeddable/2.2.21', 'org.jetbrains.kotlin/kotlin-stdlib/2.2.21',
    'org.jetbrains.kotlin/kotlin-script-runtime/2.2.21', 'org.jetbrains.kotlin/kotlin-reflect/1.6.10',
    'org.jetbrains.intellij.deps/trove4j/1.0.20200330', 'org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.8.0',
    'org.jetbrains/annotations/13.0', 'junit/junit/4.13.2', 'org.hamcrest/hamcrest-core/1.3']
jars = []
for coordinate in coordinates:
    found = list((cache / coordinate).glob('*/*.jar'))
    if len(found) != 1: p.error('Missing/ambiguous compiler input: ' + coordinate)
    jars += found
sha = lambda f: hashlib.sha256(f.read_bytes()).hexdigest()
inputs = []
for i, f in enumerate(files):
    dest = out / 'source' / str(i) / f.name
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_bytes(f.read_bytes())
    inputs.append({'path': str(f), 'snapshot': str(dest), 'sha256': sha(dest)})
java = str(Path(os.environ.get('JAVA_HOME', '/usr/lib/jvm/java-17-openjdk-amd64')) / 'bin/java')
cp = os.pathsep.join(map(str, jars))
jar = out / 'navigation.jar'
commands = {
    'compile': [java, '-Xmx1g', '-cp', cp, 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler', '-no-stdlib', '-no-reflect',
        '-jvm-target', '17', '-classpath', cp, '-d', str(jar)] + [entry['snapshot'] for entry in inputs],
    'run': [java, '-Djava.io.tmpdir=' + str(out / 'temporary'), '-cp', str(jar) + os.pathsep + cp, 'com.code2hack.eyeprojector.directrg.ScenariosKt'],
    'unit': [java, '-cp', str(jar) + os.pathsep + cp, 'org.junit.runner.JUnitCore',
        'com.code2hack.eyeprojector.directhost.ProjectedAppLaunchTest', 'com.code2hack.eyeprojector.directhost.ProjectionVideoPowerTest'],
}
(out / 'temporary').mkdir()
record = {'scope': 'Exact Activity and Phone Session input and power caller bodies on actual InputWork, launch executor, power and usability state, HID merger, coordinate editing and input adapters. Android widgets, retained Glasses session, JNI/SharedMemory, device power observation, video producer and TLS are explicit host boundaries.',
    'inputs': inputs, 'dependencies': [{'path': str(f), 'sha256': sha(f)} for f in jars], 'commands': commands,
    'sourceBodies': {'activity': activity_blocks, 'phone': phone_blocks, 'wire': wire, 'coordinateRouter': coordinate_router}, 'runnerSha256': sha(Path(__file__)),
    'productionSources': [{'path': str(f), 'sha256': sha(f)} for f in [glass / 'ReceiverActivity.kt', host / 'ShellMain.kt']]}
try:
    for phase, limit in [('compile', 60), ('run', 30), ('unit', 30)]:
        with (out / (phase + '.log')).open('w') as log:
            r = subprocess.run(commands[phase], stdout=log, stderr=subprocess.STDOUT, timeout=limit)
        record[phase + 'Exit'] = r.returncode
        print((out / (phase + '.log')).read_text(), end='')
        if r.returncode: break
finally:
    (out / 'result.json').write_text(json.dumps(record, indent=2) + '\n')
raise SystemExit(0 if all(record.get(n + 'Exit') == 0 for n in ['compile', 'run', 'unit']) else 1)
