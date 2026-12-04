# Third-party notices

Quadruple Recorder (named Triple Recorder up to version 1.3.5) consists of a phone app and a watch app, both written in
Kotlin on the Android SDK. The third-party code inside the two apps (APKs) is the Kotlin standard library with the small
JetBrains annotations library it brings with it, and the Google Play services Wearable library with the Google Play
services and AndroidX libraries it brings with it. Every Kotlin app carries the standard library. The Wearable library
carries the messages and the recorded file between the phone and the watch. All of them are listed below. The Apache
License text is at the end of this file, and the terms of Google Play services are published by Google at
https://developer.android.com/studio/terms. The build tools (Android Gradle Plugin, Kotlin compiler, Gradle) are not
part of the apps.

The sources in the next table were read to learn how the devices talk. No code from them is copied into this
repository. These authors' work remains theirs, under their own licenses, and the credit to them is part of the
LICENSE (Section 6): keep it in every copy and fork.

| Source | License | Used for |
|---|---|---|
| 3-Space Suite (https://github.com/YostLabs/3SpaceSuite-Python) and 3-Space API (https://github.com/YostLabs/3SpacePythonPackage), by Yost Labs Inc., Copyright (c) 2025 Yost Labs Inc. | MIT | TSS-3 command numbers, settings names, binary log layout, file download. Our Kotlin code was written from it. |
| colmi_r02_client (https://github.com/tahnok/colmi_r02_client), by Wesley Ellis, Copyright (c) 2024 Wesley Ellis | MIT | COLMI ring packet format and commands. |
| example-data-collection-colmi-r02 (https://github.com/edgeimpulse/example-data-collection-colmi-r02), by Edge Impulse Inc., Copyright (c) 2025 EdgeImpulse Inc. | The Clear BSD License | COLMI ring raw-sensor stream. |
| colmi-r12-zwift (https://github.com/DevanMetz/colmi-r12-zwift), by Devan Metz, Copyright (c) 2026 Devan Metz | MIT | Ring firmware image layout (used in Modal Ring, which builds the ring firmware this app expects). |
| ATC_RF03_Ring (https://github.com/atc1441/ATC_RF03_Ring), by atc1441 | GNU GPL v3.0 | Findings on the ring firmware (used in Modal Ring, which builds the ring firmware this app expects). |

## Code inside the app or in this repository under its own license

| Component | Author | License | Where |
|---|---|---|---|
| Kotlin standard library 1.9.24 | JetBrains s.r.o. and Kotlin Programming Language contributors | Apache License 2.0 | Built into every copy of the phone app and the watch app |
| JetBrains Java Annotations 13.0 (`org.jetbrains:annotations`, published as IntelliJ IDEA Annotations) | JetBrains s.r.o. | Apache License 2.0 | Built into every copy of the phone app and the watch app. The Kotlin standard library brings it with it. |
| Google Play services Wearable 18.1.0 (`com.google.android.gms:play-services-wearable`), with Base 18.0.1, Basement 18.0.0 and Tasks 18.0.1 | Google LLC | Android Software Development Kit License (https://developer.android.com/studio/terms) | Built into the phone app and the watch app. It links the two apps over the Wearable Data Layer. |
| AndroidX libraries that Google Play services brings with it: annotation 1.1.0, arch core-common 2.0.0 and core-runtime 2.0.0, asynclayoutinflater 1.0.0, collection 1.0.0, coordinatorlayout 1.0.0, core 1.2.0, cursoradapter 1.0.0, customview 1.0.0, documentfile 1.0.0, drawerlayout 1.0.0, fragment 1.0.0, interpolator 1.0.0, legacy-support-core-ui 1.0.0, legacy-support-core-utils 1.0.0, lifecycle-common, -livedata, -livedata-core, -runtime and -viewmodel 2.0.0, loader 1.0.0, localbroadcastmanager 1.0.0, print 1.0.0, slidingpanelayout 1.0.0, swiperefreshlayout 1.0.0, versionedparcelable 1.1.0, viewpager 1.0.0 | Google LLC (The Android Open Source Project) | Apache License 2.0 | Built into the phone app and the watch app |
| Gradle wrapper (`gradlew`, `gradlew.bat`, `gradle/wrapper/`) | The Gradle authors | Apache License 2.0 | This repository, to run the build |

## Ring firmware and names

The ring firmware the app expects (Stage H, 1.01.15) is a patched build of the ring maker's own firmware. That
firmware belongs to its maker; it is not in this repository and this repository's license does not cover it.

Names of products and companies (Yost Labs, TSS-3, COLMI, Samsung, Galaxy Watch, Google, Wear OS, Android) belong to their owners and are used here
only to say which devices the app works with.

## MIT License text

This is the license of 3-Space Suite and 3-Space API. The same terms apply to colmi_r02_client (Copyright (c) 2024
Wesley Ellis) and colmi-r12-zwift (Copyright (c) 2026 Devan Metz).

Copyright (c) 2025 Yost Labs Inc.

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
documentation files (the "Software"), to deal in the Software without restriction, including without limitation the
rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit
persons to whom the Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial portions of the
Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE
WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR
OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

## The Clear BSD License text (example-data-collection-colmi-r02)

The Clear BSD License

Copyright (c) 2025 EdgeImpulse Inc.
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted (subject to the limitations in the disclaimer
below) provided that the following conditions are met:

* Redistributions of source code must retain the above copyright notice,
  this list of conditions and the following disclaimer.

* Redistributions in binary form must reproduce the above copyright
  notice, this list of conditions and the following disclaimer in the
  documentation and/or other materials provided with the distribution.

* Neither the name of the copyright holder nor the names of its
  contributors may be used to endorse or promote products derived from this
  software without specific prior written permission.

NO EXPRESS OR IMPLIED LICENSES TO ANY PARTY'S PATENT RIGHTS ARE GRANTED BY
THIS LICENSE. THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND
CONTRIBUTORS "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A
PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR
CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL,
EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO,
PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR
BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER
IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
POSSIBILITY OF SUCH DAMAGE.

## Apache License 2.0 text (Kotlin standard library, JetBrains Java Annotations, AndroidX libraries, Gradle wrapper)

Apache License

Version 2.0, January 2004

http://www.apache.org/licenses/

TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION

1. Definitions.

"License" shall mean the terms and conditions for use, reproduction,
and distribution as defined by Sections 1 through 9 of this document.

"Licensor" shall mean the copyright owner or entity authorized by
the copyright owner that is granting the License.

"Legal Entity" shall mean the union of the acting entity and all
other entities that control, are controlled by, or are under common
control with that entity. For the purposes of this definition,
"control" means (i) the power, direct or indirect, to cause the
direction or management of such entity, whether by contract or
otherwise, or (ii) ownership of fifty percent (50%) or more of the
outstanding shares, or (iii) beneficial ownership of such entity.

"You" (or "Your") shall mean an individual or Legal Entity
exercising permissions granted by this License.

"Source" form shall mean the preferred form for making modifications,
including but not limited to software source code, documentation
source, and configuration files.

"Object" form shall mean any form resulting from mechanical
transformation or translation of a Source form, including but
not limited to compiled object code, generated documentation,
and conversions to other media types.

"Work" shall mean the work of authorship, whether in Source or
Object form, made available under the License, as indicated by a
copyright notice that is included in or attached to the work
(an example is provided in the Appendix below).

"Derivative Works" shall mean any work, whether in Source or Object
form, that is based on (or derived from) the Work and for which the
editorial revisions, annotations, elaborations, or other modifications
represent, as a whole, an original work of authorship. For the purposes
of this License, Derivative Works shall not include works that remain
separable from, or merely link (or bind by name) to the interfaces of,
the Work and Derivative Works thereof.

"Contribution" shall mean any work of authorship, including
the original version of the Work and any modifications or additions
to that Work or Derivative Works thereof, that is intentionally
submitted to Licensor for inclusion in the Work by the copyright owner
or by an individual or Legal Entity authorized to submit on behalf of
the copyright owner. For the purposes of this definition, "submitted"
means any form of electronic, verbal, or written communication sent
to the Licensor or its representatives, including but not limited to
communication on electronic mailing lists, source code control systems,
and issue tracking systems that are managed by, or on behalf of, the
Licensor for the purpose of discussing and improving the Work, but
excluding communication that is conspicuously marked or otherwise
designated in writing by the copyright owner as "Not a Contribution."

"Contributor" shall mean Licensor and any individual or Legal Entity
on behalf of whom a Contribution has been received by Licensor and
subsequently incorporated within the Work.

2. Grant of Copyright License. Subject to the terms and conditions of
this License, each Contributor hereby grants to You a perpetual,
worldwide, non-exclusive, no-charge, royalty-free, irrevocable
copyright license to reproduce, prepare Derivative Works of,
publicly display, publicly perform, sublicense, and distribute the
Work and such Derivative Works in Source or Object form.

3. Grant of Patent License. Subject to the terms and conditions of
this License, each Contributor hereby grants to You a perpetual,
worldwide, non-exclusive, no-charge, royalty-free, irrevocable
(except as stated in this section) patent license to make, have made,
use, offer to sell, sell, import, and otherwise transfer the Work,
where such license applies only to those patent claims licensable
by such Contributor that are necessarily infringed by their
Contribution(s) alone or by combination of their Contribution(s)
with the Work to which such Contribution(s) was submitted. If You
institute patent litigation against any entity (including a
cross-claim or counterclaim in a lawsuit) alleging that the Work
or a Contribution incorporated within the Work constitutes direct
or contributory patent infringement, then any patent licenses
granted to You under this License for that Work shall terminate
as of the date such litigation is filed.

4. Redistribution. You may reproduce and distribute copies of the
Work or Derivative Works thereof in any medium, with or without
modifications, and in Source or Object form, provided that You
meet the following conditions:

(a) You must give any other recipients of the Work or
Derivative Works a copy of this License; and

(b) You must cause any modified files to carry prominent notices
stating that You changed the files; and

(c) You must retain, in the Source form of any Derivative Works
that You distribute, all copyright, patent, trademark, and
attribution notices from the Source form of the Work,
excluding those notices that do not pertain to any part of
the Derivative Works; and

(d) If the Work includes a "NOTICE" text file as part of its
distribution, then any Derivative Works that You distribute must
include a readable copy of the attribution notices contained
within such NOTICE file, excluding those notices that do not
pertain to any part of the Derivative Works, in at least one
of the following places: within a NOTICE text file distributed
as part of the Derivative Works; within the Source form or
documentation, if provided along with the Derivative Works; or,
within a display generated by the Derivative Works, if and
wherever such third-party notices normally appear. The contents
of the NOTICE file are for informational purposes only and
do not modify the License. You may add Your own attribution
notices within Derivative Works that You distribute, alongside
or as an addendum to the NOTICE text from the Work, provided
that such additional attribution notices cannot be construed
as modifying the License.

You may add Your own copyright statement to Your modifications and
may provide additional or different license terms and conditions
for use, reproduction, or distribution of Your modifications, or
for any such Derivative Works as a whole, provided Your use,
reproduction, and distribution of the Work otherwise complies with
the conditions stated in this License.

5. Submission of Contributions. Unless You explicitly state otherwise,
any Contribution intentionally submitted for inclusion in the Work
by You to the Licensor shall be under the terms and conditions of
this License, without any additional terms or conditions.
Notwithstanding the above, nothing herein shall supersede or modify
the terms of any separate license agreement you may have executed
with Licensor regarding such Contributions.

6. Trademarks. This License does not grant permission to use the trade
names, trademarks, service marks, or product names of the Licensor,
except as required for reasonable and customary use in describing the
origin of the Work and reproducing the content of the NOTICE file.

7. Disclaimer of Warranty. Unless required by applicable law or
agreed to in writing, Licensor provides the Work (and each
Contributor provides its Contributions) on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
implied, including, without limitation, any warranties or conditions
of TITLE, NON-INFRINGEMENT, MERCHANTABILITY, or FITNESS FOR A
PARTICULAR PURPOSE. You are solely responsible for determining the
appropriateness of using or redistributing the Work and assume any
risks associated with Your exercise of permissions under this License.

8. Limitation of Liability. In no event and under no legal theory,
whether in tort (including negligence), contract, or otherwise,
unless required by applicable law (such as deliberate and grossly
negligent acts) or agreed to in writing, shall any Contributor be
liable to You for damages, including any direct, indirect, special,
incidental, or consequential damages of any character arising as a
result of this License or out of the use or inability to use the
Work (including but not limited to damages for loss of goodwill,
work stoppage, computer failure or malfunction, or any and all
other commercial damages or losses), even if such Contributor
has been advised of the possibility of such damages.

9. Accepting Warranty or Additional Liability. While redistributing
the Work or Derivative Works thereof, You may choose to offer,
and charge a fee for, acceptance of support, warranty, indemnity,
or other liability obligations and/or rights consistent with this
License. However, in accepting such obligations, You may act only
on Your own behalf and on Your sole responsibility, not on behalf
of any other Contributor, and only if You agree to indemnify,
defend, and hold each Contributor harmless for any liability
incurred by, or claims asserted against, such Contributor by reason
of your accepting any such warranty or additional liability.

END OF TERMS AND CONDITIONS
