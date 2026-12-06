Run `python3 directrg/src/test/navigation-v043/run.py --output-dir /absolute/new/evidence/path`.
The runner reads cached Kotlin 2.2.21/JUnit compiler dependencies and writes only its output directory.
It does not invoke Gradle, Android SDK tools or devices.

This suite compiles the complete current navigation and resize methods extracted from
`ReceiverActivity`, the navigation/receipt methods and wire-navigation branch from
`ShellMain`, and the actual `InputWork` FIFO, `ProjectedAppLaunch`, native swipe adapter,
completed-input consumer, Phone HID merger/gesture grammar, coordinate controller/router
and touch dispatcher.
The source bodies, inputs and dependency hashes accompany each run.

The paired fixture exercises all four navigation cells through registered native swipe
callbacks and Phone HID DOWN/UP edges, plus ordinary and same-package app navigation,
Anchor Settings Back, two-Back exit, grid component variants and stale original callbacks.
It queues Tap and Scroll while Back's foreground query is outstanding for native NAVIGATE,
stamped Phone HID and a delayed HID gesture, and compares actual stock output order.
It also checks an earlier Home commit contending for the merger and Stop during the query.
On the assembled branch, the same runner uses the production power and usability state
and sends encoded ON and OFF frames through the Session receive path. It holds foreground
and mode decisions across a power transition to verify that old Back, Tap and Scroll
retire in their original generation and fresh commands retain their order after wake.
The ordinary launch unit tests also run against current production sources.

Android widgets/registration delivery, retained session/owner APIs, cancellation, usability
publication and TLS transport are explicit boundaries. Tests establish request ordering,
exact captured exit targets and workspace retention in those boundaries. They do not prove
firmware delivery, Android lifecycle, physical Glasses output or actual Phone/local resource
release. The Manager's matched-device run must verify those outcomes.
