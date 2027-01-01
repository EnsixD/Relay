# Third-party notices

- AndroidX Activity, Lifecycle and Jetpack Compose are provided by the Android Open Source Project under the [Apache License 2.0](docs/Apache-2.0.txt). Kotlin and kotlinx.coroutines are distributed under the same license.
- The Windows, Android and Linux network executables use the [Go standard library](https://go.dev/) under the [Go license](docs/Go-LICENSE).
- The core links [XTLS REALITY](https://github.com/XTLS/REALITY) and [uTLS](https://github.com/refraction-networking/utls). See [network dependency notices](docs/Go-dependencies.txt) for exact versions, source locations and license texts.
- [Lucide](icons/Lucide-LICENSE) and [Lobe Icons](icons/Lobe-LICENSE) retain their respective licenses. [Service logos](icons/SOURCES.md) identify their owners. No affiliation or endorsement is implied.

## Routing data

Relay 1.2.4 includes a compiled subset of [Loyalsoldier/v2ray-rules-dat](https://github.com/Loyalsoldier/v2ray-rules-dat).
The [source manifest](routing/routing-sources.txt) records both upstream files, their SHA-256 digests and the categories selected by [the compiler](routing/compile_geo.py).
See the [upstream GPL-3.0 license](routing/Loyalsoldier-LICENSE.txt).
This product includes GeoLite2 data created by MaxMind, available from [MaxMind](https://www.maxmind.com/).
Domain data includes [V2Fly domain-list-community](https://github.com/v2fly/domain-list-community).

`direct-domains.json` includes selected game and Russian service domains from
[V2Fly Domain list community](https://github.com/v2fly/domain-list-community/tree/5343d81a067f804973486eb9986977b298959363/data).
The list is bundled locally and uses domain suffixes.

MIT License

Copyright (c) 2018-2019 V2Ray

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
