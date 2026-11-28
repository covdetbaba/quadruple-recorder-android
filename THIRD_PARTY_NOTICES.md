# Third-party notices

Triple Recorder uses no third-party libraries: the app is written in Kotlin on the Android SDK only.
The build uses the Android Gradle Plugin and Kotlin (Apache License 2.0), which are not part of the app.

The material below was read to learn how the devices talk. No third-party code is copied into this repository.

| Source | License | Used for |
|---|---|---|
| Yost Labs 3-Space Suite / 3-Space API (Python), Yost Labs Inc. | MIT | TSS-3 command numbers, settings names, binary log layout, file download. Our Kotlin code was written from it. |
| tahnok/colmi_r02_client (https://github.com/tahnok/colmi_r02_client) | MIT | COLMI ring packet format and commands. |
| edgeimpulse/example-data-collection-colmi-r02 (https://github.com/edgeimpulse/example-data-collection-colmi-r02), Edge Impulse Inc. | The Clear BSD License | COLMI ring raw-sensor stream. |
| DevanMetz/colmi-r12-zwift (https://github.com/DevanMetz/colmi-r12-zwift) | MIT | Ring firmware image layout (used in Modal Ring, which builds the ring firmware this app expects). |

The ring firmware the app expects (Stage H, 1.01.15) is a patched build of the ring maker's own firmware. That
firmware belongs to its maker; it is not in this repository and this repository's license does not cover it.

Names of products and companies (Yost Labs, TSS-3, COLMI, Samsung, Android) belong to their owners and are used here
only to say which devices the app works with.

## MIT License text (Yost Labs 3-Space API; the same terms apply to the other MIT sources with their own copyright lines)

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
