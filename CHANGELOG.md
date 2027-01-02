# Changelog

## [1.39.0](https://github.com/yschimke/android-simulator/compare/v1.38.0...v1.39.0) (2027-01-02)


### Features

* **simulator:** our apksim build 2027.01.02, level with aglose's main ([#935](https://github.com/yschimke/android-simulator/issues/935)) ([14d2ec4](https://github.com/yschimke/android-simulator/commit/14d2ec4e1665b2dfe63667c3ff06b7d900d5ab43))


### Bug Fixes

* **cli:** refuse a --desktop launch with --prop that apksim cannot run ([#933](https://github.com/yschimke/android-simulator/issues/933)) ([8fda1de](https://github.com/yschimke/android-simulator/commit/8fda1de989484b245f8dac41d81a57cef2994550))
* **deps:** update dependency io.modelcontextprotocol:kotlin-sdk-server to v0.17.2 ([#934](https://github.com/yschimke/android-simulator/issues/934)) ([1bd3948](https://github.com/yschimke/android-simulator/commit/1bd3948e988d4c17e7a44b78e915ad878bc401e1))
* **simulator:** make live reload show the edit on the Robolectric engine ([#931](https://github.com/yschimke/android-simulator/issues/931)) ([1cd834a](https://github.com/yschimke/android-simulator/commit/1cd834a55627b740f2a0a4a8e33575341aa61dd1))
* **simulator:** run on Robolectric 4.19 and drop the workarounds it covers ([#937](https://github.com/yschimke/android-simulator/issues/937)) ([c787d65](https://github.com/yschimke/android-simulator/commit/c787d653dc6e189012a6d9092c6dbca6742e55dd))

## [1.38.0](https://github.com/yschimke/android-simulator/compare/v1.37.0...v1.38.0) (2027-01-01)


### Features

* **cli:** add --prop to choose how an apksim device describes itself ([#927](https://github.com/yschimke/android-simulator/issues/927)) ([970c395](https://github.com/yschimke/android-simulator/commit/970c3950a04b1d3553ddf7c276d8adc3a034737e))


### Bug Fixes

* **deps:** update dependency io.modelcontextprotocol:kotlin-sdk-server to v0.17.1 ([#840](https://github.com/yschimke/android-simulator/issues/840)) ([aab82fd](https://github.com/yschimke/android-simulator/commit/aab82fd8686f1b5d390afb61f8d0c3a538a5c39e))
* **deps:** update the daemon's data extractors to 3.30.5 and contracts to 3.52.1 ([#930](https://github.com/yschimke/android-simulator/issues/930)) ([df145be](https://github.com/yschimke/android-simulator/commit/df145be5210c2f3b3cc882603d766a420e270fe3))

## [1.37.0](https://github.com/yschimke/android-simulator/compare/v1.36.0...v1.37.0) (2026-12-30)


### Features

* **simulator:** control panels on the apksim backend ([#924](https://github.com/yschimke/android-simulator/issues/924)) ([69504d2](https://github.com/yschimke/android-simulator/commit/69504d246a62d8f0711e69fd3fb86f42ab4b18c1))


### Bug Fixes

* **simulator:** our apksim build 2026.12.30.2, with network and web pages in a sandbox ([#922](https://github.com/yschimke/android-simulator/issues/922)) ([59aae5e](https://github.com/yschimke/android-simulator/commit/59aae5e8eee449052e5414ec0e0b2f7c4078bd07))

## [1.36.0](https://github.com/yschimke/android-simulator/compare/v1.35.0...v1.36.0) (2026-12-30)


### Features

* **service:** embedded sessions on the default engine, and its app pictures ([#914](https://github.com/yschimke/android-simulator/issues/914)) ([940fa8f](https://github.com/yschimke/android-simulator/commit/940fa8f0beb7e8a3aa51945394143c4c0445e409))
* **service:** kept app data, sleeping sessions and handoffs on apksim ([#918](https://github.com/yschimke/android-simulator/issues/918)) ([c7e63ee](https://github.com/yschimke/android-simulator/commit/c7e63ee5e4ca14129d9848fe4c4134f519ec4900))
* **service:** phone and watch pairs on apksim ([#912](https://github.com/yschimke/android-simulator/issues/912)) ([4092b9c](https://github.com/yschimke/android-simulator/commit/4092b9cc0e3e6c136fec677b47ccebe715b86f45))
* **service:** show the latest app builds and an engine menu on an app's page ([#910](https://github.com/yschimke/android-simulator/issues/910)) ([f4ab743](https://github.com/yschimke/android-simulator/commit/f4ab743e71d146d60c7d17c84d4a1aea9ad9ac9c))
* **service:** watch faces without code run on apksim, with our build 2026.12.30.1 ([#919](https://github.com/yschimke/android-simulator/issues/919)) ([fae48ef](https://github.com/yschimke/android-simulator/commit/fae48ef0ff7a03dae29297b43981d5d5fa9425ed))
* **simulator:** --pair runs on apksim ([#920](https://github.com/yschimke/android-simulator/issues/920)) ([0f8ad27](https://github.com/yschimke/android-simulator/commit/0f8ad2756574f1d3d2bb71b1577b1191091e7610))
* **simulator:** say in the log on apksim too when a server refuses the simulated sign-in ([#917](https://github.com/yschimke/android-simulator/issues/917)) ([fa7e3e2](https://github.com/yschimke/android-simulator/commit/fa7e3e2f5ce00e6a4cde90adbfb274392a084b3a))
* **simulator:** the simulator's Firebase Auth emulator on apksim too ([#915](https://github.com/yschimke/android-simulator/issues/915)) ([8ab0c2f](https://github.com/yschimke/android-simulator/commit/8ab0c2f4610bd1d01b4f211ee4bc4095a310bb7d))


### Bug Fixes

* **simulator:** --pair stays on the simulator with several apps or an apksim without the Data Layer ([#921](https://github.com/yschimke/android-simulator/issues/921)) ([a0b3f9d](https://github.com/yschimke/android-simulator/commit/a0b3f9d46a506474fc6623986ecbacef10b528e8))
* **simulator:** paused and long-running sessions keep running ([#916](https://github.com/yschimke/android-simulator/issues/916)) ([b590a40](https://github.com/yschimke/android-simulator/commit/b590a40fb8462ecb1689a895e11f941ce78dcfaf))
* **simulator:** say in logcat when a server refuses the simulated sign-in ([#911](https://github.com/yschimke/android-simulator/issues/911)) ([dcd056c](https://github.com/yschimke/android-simulator/commit/dcd056cfb0e59119f92b081aa8d02ec4fbbc6823))

## [1.35.0](https://github.com/yschimke/android-simulator/compare/v1.34.0...v1.35.0) (2026-12-30)


### Features

* **service:** show apksim's WebView pages with WebKitGTK in the images and packages ([#902](https://github.com/yschimke/android-simulator/issues/902)) ([f500aec](https://github.com/yschimke/android-simulator/commit/f500aec76315d74ed88f3ad4a089f270d6a03ee3))
* **simulator:** Bluetooth headphones and serial devices on apksim, with our build 2026.12.29.1 ([#907](https://github.com/yschimke/android-simulator/issues/907)) ([b9d145e](https://github.com/yschimke/android-simulator/commit/b9d145e3d0be41d20d42fd1f45efb3bdce49ebd5))
* **simulator:** the on-device model and App Functions on apksim, and its fixtures in the service ([#905](https://github.com/yschimke/android-simulator/issues/905)) ([6b5fa36](https://github.com/yschimke/android-simulator/commit/6b5fa36504f32f01a004307e88c349e7bc511b4a))

## [1.34.0](https://github.com/yschimke/android-simulator/compare/v1.33.0...v1.34.0) (2026-12-28)


### Features

* apksim is the default for --desktop on Linux ([#891](https://github.com/yschimke/android-simulator/issues/891)) ([3327a4b](https://github.com/yschimke/android-simulator/commit/3327a4b2c16f437184eb4769dd1f446330d6f242))
* apksim is the default on Apple silicon Macs ([#893](https://github.com/yschimke/android-simulator/issues/893)) ([6aeb0db](https://github.com/yschimke/android-simulator/commit/6aeb0db9e2c184cb35dd1718862585dc5878f431))
* **service:** a view-only link is enough to watch a session ([#862](https://github.com/yschimke/android-simulator/issues/862)) ([33c8611](https://github.com/yschimke/android-simulator/commit/33c86118fe95ca2749263d6608c2e331d92d4020))
* **simulator:** a phone's home screen with --launcher on the aglose backend ([#892](https://github.com/yschimke/android-simulator/issues/892)) ([caecf49](https://github.com/yschimke/android-simulator/commit/caecf49dadf883b5f81e32db818f15c1014c0745))
* **simulator:** apps on the apksim backend hear a person's microphone ([#895](https://github.com/yschimke/android-simulator/issues/895)) ([bb8adab](https://github.com/yschimke/android-simulator/commit/bb8adab358ddb556c83cb2e5ea1cb274c376f4f9))
* **simulator:** apps that record run on apksim in the desktop window too ([#900](https://github.com/yschimke/android-simulator/issues/900)) ([f486f36](https://github.com/yschimke/android-simulator/commit/f486f36b1d3b05907fca1e58944612a12e5b5e89))
* **simulator:** move to our apksim build 2026.12.28.3, with MediaPlayer, SoundPool and the home screen ([#898](https://github.com/yschimke/android-simulator/issues/898)) ([5e874df](https://github.com/yschimke/android-simulator/commit/5e874df915f9b719621f73bd13732c33d275664b))
* **simulator:** move to our apksim build 2026.12.28.4, with the microphone and the old camera API ([#899](https://github.com/yschimke/android-simulator/issues/899)) ([803e5cc](https://github.com/yschimke/android-simulator/commit/803e5cca85048ce8fa05e80ce4488c43c04f6a45))
* **simulator:** play the sound of apps on the apksim backend ([#890](https://github.com/yschimke/android-simulator/issues/890)) ([5cd7453](https://github.com/yschimke/android-simulator/commit/5cd7453ccb00e2806a748c3c26204343f36f2ba8))
* **simulator:** the app's data on apksim comes from our own plugin ([#894](https://github.com/yschimke/android-simulator/issues/894)) ([c8b8344](https://github.com/yschimke/android-simulator/commit/c8b834466d3da6f3d386c045a31efc00903afb36))
* **simulator:** Watch Face Push on apksim comes from our own plugin ([#896](https://github.com/yschimke/android-simulator/issues/896)) ([3b160fc](https://github.com/yschimke/android-simulator/commit/3b160fc63cc3713ec8ba8ea0a51eee94630263b8))


### Bug Fixes

* **simulator:** move the aglose backend to our apksim build 2026.12.28.2 ([#887](https://github.com/yschimke/android-simulator/issues/887)) ([a586750](https://github.com/yschimke/android-simulator/commit/a586750118c78a85db098e41e867b2775084a39b))
* **simulator:** strictMode works again on newer apksim builds ([#897](https://github.com/yschimke/android-simulator/issues/897)) ([c542e62](https://github.com/yschimke/android-simulator/commit/c542e62f0ae33cc5d6ce66114ee225ddfa96d3c5))

## [1.33.0](https://github.com/yschimke/android-simulator/compare/v1.32.0...v1.33.0) (2026-12-28)


### Features

* **service:** give apksim sessions the jail's network, and a setting for the default backend ([#877](https://github.com/yschimke/android-simulator/issues/877)) ([93b11ed](https://github.com/yschimke/android-simulator/commit/93b11eddcd589ce915271293bc15088fa74c1369))
* **simulator:** download apksim on Apple silicon Macs too ([#881](https://github.com/yschimke/android-simulator/issues/881)) ([5febb19](https://github.com/yschimke/android-simulator/commit/5febb19998271cd4fd215dc351c3b299920142db))
* **simulator:** move the aglose backend to our Linux build 2026.12.28 ([#876](https://github.com/yschimke/android-simulator/issues/876)) ([5a16f4d](https://github.com/yschimke/android-simulator/commit/5a16f4d56e835062639d0559c91625eb5aae256e))
* **simulator:** run --desktop apps on the aglose backend ([#879](https://github.com/yschimke/android-simulator/issues/879)) ([7a59f63](https://github.com/yschimke/android-simulator/commit/7a59f637c0df53645f7682ccd0e8b747fc03b5a3))
* **simulator:** run apps on apksim by default on Linux ([#880](https://github.com/yschimke/android-simulator/issues/880)) ([0401574](https://github.com/yschimke/android-simulator/commit/0401574c90d3eb25e9dc4dbc32e296c1fc405731))


### Bug Fixes

* **simulator:** draw OpenGL ES from Java on the default engine ([#883](https://github.com/yschimke/android-simulator/issues/883)) ([b3e6385](https://github.com/yschimke/android-simulator/commit/b3e63858278ed5cd6616c0a19c1c879d4c557580))

## [1.32.0](https://github.com/yschimke/android-simulator/compare/v1.31.0...v1.32.0) (2026-12-27)


### Features

* **apksim-plugins:** draw Wear tiles and widgets with the simulator's own renderers ([#868](https://github.com/yschimke/android-simulator/issues/868)) ([7c52e73](https://github.com/yschimke/android-simulator/commit/7c52e73aba6793537eda93324c90522fa8c6b038))
* draw Wear tiles, widgets and Watch Face Format faces with our renderers on the aglose backend ([#874](https://github.com/yschimke/android-simulator/issues/874)) ([5672813](https://github.com/yschimke/android-simulator/commit/5672813d91725ed766cbef1046501b1acd7d57b9))


### Bug Fixes

* **deps:** update dependency ee.schimke.composeai:rc-players-bom to v4.22.0 ([#870](https://github.com/yschimke/android-simulator/issues/870)) ([0fe2767](https://github.com/yschimke/android-simulator/commit/0fe276710426f392265b2a0dd2da1a180b5c9170))
* **simulator:** a library without JNI_OnLoad no longer runs its dependency's twice ([#873](https://github.com/yschimke/android-simulator/issues/873)) ([92863c3](https://github.com/yschimke/android-simulator/commit/92863c3379576d4f9ebb556bf813a5f7ccda3de5))

## [1.31.0](https://github.com/yschimke/android-simulator/compare/v1.30.0...v1.31.0) (2026-12-26)


### Features

* **service:** keep an app's data between a member's sessions ([#855](https://github.com/yschimke/android-simulator/issues/855)) ([ffc79e7](https://github.com/yschimke/android-simulator/commit/ffc79e75c13d4ac69add2338874d0e16a2178a33))
* **service:** stream the moving screen as H.264 ([#857](https://github.com/yschimke/android-simulator/issues/857)) ([c6e83f4](https://github.com/yschimke/android-simulator/commit/c6e83f4211d4d4d168d4748964efc78793355a80))
* **service:** view-only links to a running session ([#854](https://github.com/yschimke/android-simulator/issues/854)) ([34e02f2](https://github.com/yschimke/android-simulator/commit/34e02f20265142514d5ff87ce74ed725a76ed71a))
* **simulator:** send full Firebase messages from the Play services plugin ([#865](https://github.com/yschimke/android-simulator/issues/865)) ([c19da8d](https://github.com/yschimke/android-simulator/commit/c19da8de1c2210764a50da576ce89aa2ddb544c4))


### Bug Fixes

* **aglose:** take the session page's touches and stream the screen ([#858](https://github.com/yschimke/android-simulator/issues/858)) ([278d850](https://github.com/yschimke/android-simulator/commit/278d850b12febe12f4c7a9f46356334600233433))
* **deps:** update dependency ee.schimke.composeai:rc-players-bom to v4.21.3 ([#859](https://github.com/yschimke/android-simulator/issues/859)) ([4e6f7f5](https://github.com/yschimke/android-simulator/commit/4e6f7f50452ba57abbf692734b8e3ecbc6bb03e4))

## [1.30.0](https://github.com/yschimke/android-simulator/compare/v1.29.0...v1.30.0) (2026-12-25)


### Features

* **service:** put our apksim build in the self-hosting and guest images ([#852](https://github.com/yschimke/android-simulator/issues/852)) ([7888e55](https://github.com/yschimke/android-simulator/commit/7888e55840699b0d480d79813a51f3152d7e47a2))
* **simulator:** move the aglose backend to our Linux build 2026.12.25 ([#851](https://github.com/yschimke/android-simulator/issues/851)) ([479d156](https://github.com/yschimke/android-simulator/commit/479d156f5aa1bd95f30b302f3f9e4dcf64a73ca8))
* **simulator:** screen reader, keyboard focus and --state on the aglose backend ([#820](https://github.com/yschimke/android-simulator/issues/820)) ([7c5d5e0](https://github.com/yschimke/android-simulator/commit/7c5d5e0748ccf8a669bd14ffbc0e951ebfa251d2))


### Bug Fixes

* **deps:** update agp to v9.5.3 ([#798](https://github.com/yschimke/android-simulator/issues/798)) ([77b595c](https://github.com/yschimke/android-simulator/commit/77b595c9004abb6d558d5561ea2aa6cde8712d33))
* **deps:** update androidx ([#829](https://github.com/yschimke/android-simulator/issues/829)) ([2d6ab47](https://github.com/yschimke/android-simulator/commit/2d6ab470961a24b781cc03fd96c41c53b923be09))
* **deps:** update compose-multiplatform to v1.13.0 ([#831](https://github.com/yschimke/android-simulator/issues/831)) ([e6e5da4](https://github.com/yschimke/android-simulator/commit/e6e5da4f7f31016fd70f477884e7628a82a4882c))
* **deps:** update dependency androidx.wear.watchface:watchface-complications-data-source-ktx to v1.3.0 ([#832](https://github.com/yschimke/android-simulator/issues/832)) ([32a3301](https://github.com/yschimke/android-simulator/commit/32a330161ae298e331a897ef9e1724d2589a0236))
* **deps:** update dependency com.android.tools.emulator:proto to v32.5.3 ([#808](https://github.com/yschimke/android-simulator/issues/808)) ([64bc1eb](https://github.com/yschimke/android-simulator/commit/64bc1eb8de7173a204e9e337f350aa4badba7562))
* **deps:** update dependency com.google.android.gms:play-services-base to v18.11.1 ([#833](https://github.com/yschimke/android-simulator/issues/833)) ([7e4dbbd](https://github.com/yschimke/android-simulator/commit/7e4dbbddb6ab49aafae0248e236b13fb9a400cb7))
* **deps:** update dependency com.google.android.gms:play-services-maps to v20 ([#849](https://github.com/yschimke/android-simulator/issues/849)) ([c1e24d0](https://github.com/yschimke/android-simulator/commit/c1e24d0f4c9b4d6a8972f1ede7d608087496af33))
* **deps:** update dependency com.google.android.gms:play-services-wearable to v20 ([#850](https://github.com/yschimke/android-simulator/issues/850)) ([d4c9b65](https://github.com/yschimke/android-simulator/commit/d4c9b65925deb03792c76d9a6c6c44baf5d35fbd))
* **deps:** update dependency com.google.guava:guava to v33.7.2 ([#835](https://github.com/yschimke/android-simulator/issues/835)) ([c5097be](https://github.com/yschimke/android-simulator/commit/c5097be4e239f7635b0973184ccdb9e1734bf880))
* **deps:** update dependency com.microsoft.playwright:playwright to v1.66.1 ([#836](https://github.com/yschimke/android-simulator/issues/836)) ([7d07754](https://github.com/yschimke/android-simulator/commit/7d07754518a4ffb0b7a9f1e5a1df0def2734f017))
* **deps:** update dependency ee.schimke.composeai:compose-preview-contracts-bom to v3.52.0 ([#838](https://github.com/yschimke/android-simulator/issues/838)) ([5f5cece](https://github.com/yschimke/android-simulator/commit/5f5cece5bdbab435fee744df9c9c5de4cebc4d55))
* **deps:** update dependency ee.schimke.composeai:rc-players-bom to v4.21.2 ([#839](https://github.com/yschimke/android-simulator/issues/839)) ([32d7927](https://github.com/yschimke/android-simulator/commit/32d7927bbd7cde1b38fb6373644a3ef060ab3fc2))
* **deps:** update dependency net.java.dev.jna:jna to v5.19.1 ([#841](https://github.com/yschimke/android-simulator/issues/841)) ([192bfb5](https://github.com/yschimke/android-simulator/commit/192bfb54c7f94b07b44d94016291b140f91d0f98))
* **deps:** update dependency org.bouncycastle:bcprov-jdk18on to v1.87 ([#842](https://github.com/yschimke/android-simulator/issues/842)) ([e041707](https://github.com/yschimke/android-simulator/commit/e041707c0d00d41f4b77f777461cd12039e3905a))
* **deps:** update dependency org.gradle:gradle-tooling-api to v9.9.4 ([#809](https://github.com/yschimke/android-simulator/issues/809)) ([404eb26](https://github.com/yschimke/android-simulator/commit/404eb2638932d5dee535d2e08ca143960956a3b1))
* **deps:** update dependency org.slf4j:slf4j-nop to v2.0.20 ([#811](https://github.com/yschimke/android-simulator/issues/811)) ([d2bf0d0](https://github.com/yschimke/android-simulator/commit/d2bf0d0dc4c91b22151fab943bdf7f568e4a3e5c))
* **deps:** update grpc ([#843](https://github.com/yschimke/android-simulator/issues/843)) ([14b1d5f](https://github.com/yschimke/android-simulator/commit/14b1d5f626b829223b11a5a04b06030a5c4dc455))
* **deps:** update kotlin to v2.5.0, the MCP SDK to v0.17.0 and ktfmt to v0.29.0 ([#848](https://github.com/yschimke/android-simulator/issues/848)) ([c5219da](https://github.com/yschimke/android-simulator/commit/c5219da8079b10e7d5558c65492be57ad8d850bc))
* **deps:** update ktor to v3.6.3 ([#827](https://github.com/yschimke/android-simulator/issues/827)) ([4898de8](https://github.com/yschimke/android-simulator/commit/4898de8ecda0b0b9f08556f29274acae5bd4b8c6))

## [1.29.0](https://github.com/yschimke/android-simulator/compare/v1.28.0...v1.29.0) (2026-12-25)


### ⚠ BREAKING CHANGES

* **service:** remove the RC streaming transport ([#786](https://github.com/yschimke/android-simulator/issues/786))

### Features

* **aglose:** strictMode, leaks and theme come from our own plugin for apksim ([#796](https://github.com/yschimke/android-simulator/issues/796)) ([155e8a9](https://github.com/yschimke/android-simulator/commit/155e8a9d087bf5dec44572840b999527cada8560))
* **aglose:** the privacy audit and personal data reads on the apksim backend ([#806](https://github.com/yschimke/android-simulator/issues/806)) ([1c37d25](https://github.com/yschimke/android-simulator/commit/1c37d25ce4ad9dc723113b604fff3816cbde6e58))
* **service:** remove the RC streaming transport ([#786](https://github.com/yschimke/android-simulator/issues/786)) ([9e617b0](https://github.com/yschimke/android-simulator/commit/9e617b09b19e8e5dacf0d7cb883e789a27fbfcd9))
* **service:** run a session on aglose's apksim ([#789](https://github.com/yschimke/android-simulator/issues/789)) ([1ba964d](https://github.com/yschimke/android-simulator/commit/1ba964dbf391c855820dcff1a70323afde98cfd7))
* **service:** run a session on the Android CLI's apksim, and let a backend say what it can do ([#787](https://github.com/yschimke/android-simulator/issues/787)) ([8bbb52d](https://github.com/yschimke/android-simulator/commit/8bbb52de1d04565f8909a7bb52b6938109094d26))
* **simulator:** --backend adb runs an app on a real Android device ([#795](https://github.com/yschimke/android-simulator/issues/795)) ([5c3525e](https://github.com/yschimke/android-simulator/commit/5c3525ebfce6892925dafc2b10bbdee1aa59f7bf))
* **simulator:** car apps on the aglose backend use apksim's own car host ([#813](https://github.com/yschimke/android-simulator/issues/813)) ([a37154a](https://github.com/yschimke/android-simulator/commit/a37154a0280b438ba40a77172e4ce43c89f4067c))
* **simulator:** run on Robolectric 4.19-beta-1, with its tests on JUnit 6 ([#818](https://github.com/yschimke/android-simulator/issues/818)) ([184dfc8](https://github.com/yschimke/android-simulator/commit/184dfc86bc76d5fc0d91526952082103eb8534ba))
* **simulator:** the aglose backend's car host is a plugin of ours ([#788](https://github.com/yschimke/android-simulator/issues/788)) ([473e6cb](https://github.com/yschimke/android-simulator/commit/473e6cbfb9f3a2c26485cc6604b3dcfc1d3d6117))
* **simulator:** the aglose backend's headset is apksim's own again ([#815](https://github.com/yschimke/android-simulator/issues/815)) ([ae9de85](https://github.com/yschimke/android-simulator/commit/ae9de85f2a8295bccc7f3b4c7e87b52a8a59cfc7))
* **simulator:** the aglose backend's Play services are a plugin of ours ([#814](https://github.com/yschimke/android-simulator/issues/814)) ([b80b036](https://github.com/yschimke/android-simulator/commit/b80b0366cfd32652d50620930e6ca6656212709e))
* **simulator:** the aglose backend's XR headset is a plugin of ours ([#801](https://github.com/yschimke/android-simulator/issues/801)) ([ba47d65](https://github.com/yschimke/android-simulator/commit/ba47d65a60c1e6147161d6e60b4717512c5fae54))


### Bug Fixes

* **aglose:** the privacy audit does not call a place of the person's own marked ([#819](https://github.com/yschimke/android-simulator/issues/819)) ([c7ceeb6](https://github.com/yschimke/android-simulator/commit/c7ceeb6cddf498338e9e9c3b637c4d2adbac26db))
* **car:** draw section items, icons and colours, and keep Back in the car app ([#791](https://github.com/yschimke/android-simulator/issues/791)) ([9334ef3](https://github.com/yschimke/android-simulator/commit/9334ef304894b307693ebac44a59b5a6dc394f98))
* **deps:** update dependency androidx.activity:activity-compose to v1.13.1 ([#804](https://github.com/yschimke/android-simulator/issues/804)) ([19eed7b](https://github.com/yschimke/android-simulator/commit/19eed7b91eb4a98ebe46673929e2abc2fb8b3fe3))
* **deps:** update dependency androidx.sqlite:sqlite-android to v2.7.1 ([#805](https://github.com/yschimke/android-simulator/issues/805)) ([a0b25e9](https://github.com/yschimke/android-simulator/commit/a0b25e90493d918b91650fa7d3f40151ddcdd9f6))
* **deps:** update dependency app.rive:rive-android to v11.17.2 ([#807](https://github.com/yschimke/android-simulator/issues/807)) ([feae73e](https://github.com/yschimke/android-simulator/commit/feae73e0fbf73d1dfeba3c647a68833618c146df))
* keep keystore keys across a restart and move focus with the D-pad on a TV ([#800](https://github.com/yschimke/android-simulator/issues/800)) ([7d38088](https://github.com/yschimke/android-simulator/commit/7d380889b903170b4e268830e46ba76bfa53bc30))
* **simulator:** a scenario's own state files reach the aglose backend ([#777](https://github.com/yschimke/android-simulator/issues/777)) ([8b6a2db](https://github.com/yschimke/android-simulator/commit/8b6a2dbaf10b774172f4202c1ca2dad7bbe703f7))
* **simulator:** the adb backend fills the screen of a device with windows ([#816](https://github.com/yschimke/android-simulator/issues/816)) ([0abb5d6](https://github.com/yschimke/android-simulator/commit/0abb5d6e5f42bbc0e3b83565e44d88cde14c0be2))

## [1.28.0](https://github.com/yschimke/android-simulator/compare/v1.27.0...v1.28.0) (2026-12-24)


### Features

* **simulator:** backup and restore on the aglose backend ([#765](https://github.com/yschimke/android-simulator/issues/765)) ([7d7b1e9](https://github.com/yschimke/android-simulator/commit/7d7b1e9ecb8a67e22abf32c066fca7c59384601b))
* **simulator:** camera, screen recording, network and files on the aglose backend ([#753](https://github.com/yschimke/android-simulator/issues/753)) ([133f3fb](https://github.com/yschimke/android-simulator/commit/133f3fb0fc3f14d653ed3bf5af52e65a7c5cb588))
* **simulator:** composition, theme, StrictMode and leaks on the aglose backend ([#775](https://github.com/yschimke/android-simulator/issues/775)) ([4f12fbf](https://github.com/yschimke/android-simulator/commit/4f12fbf3cfa78ad09fa5145868cd613c5a97c18f))
* **simulator:** content providers, the error report and findings on the aglose backend ([#774](https://github.com/yschimke/android-simulator/issues/774)) ([d812256](https://github.com/yschimke/android-simulator/commit/d8122562e642ebb04d1c68850c7c79296e5e7441))
* **simulator:** cutouts, keyboard, toasts, lock screen and navigation bar on the aglose backend ([#759](https://github.com/yschimke/android-simulator/issues/759)) ([d1cf8ca](https://github.com/yschimke/android-simulator/commit/d1cf8ca01332d624a6d7206df9bc157432109c6d))
* **simulator:** give a watch Bluetooth, Wi-Fi and optional LTE, chosen as Wear OS does ([#744](https://github.com/yschimke/android-simulator/issues/744)) ([ee9ef3e](https://github.com/yschimke/android-simulator/commit/ee9ef3e03eaae4ab94c58e740097fe2fc2e31595))
* **simulator:** golden screenshots and the common checks on the aglose backend ([#757](https://github.com/yschimke/android-simulator/issues/757)) ([35cc4c9](https://github.com/yschimke/android-simulator/commit/35cc4c9e782f96fd03a134cedb2b11c916f31210))
* **simulator:** Google accounts, passkeys and ads on the aglose backend ([#755](https://github.com/yschimke/android-simulator/issues/755)) ([5383019](https://github.com/yschimke/android-simulator/commit/5383019a8e7949022d88aeb3fa3dda00a84018e0))
* **simulator:** Google Cast on the aglose backend ([#764](https://github.com/yschimke/android-simulator/issues/764)) ([5615506](https://github.com/yschimke/android-simulator/commit/5615506edd8e34f4f0af8d7a879c2d080d1121f0))
* **simulator:** Google Home on the aglose backend ([#770](https://github.com/yschimke/android-simulator/issues/770)) ([8e57638](https://github.com/yschimke/android-simulator/commit/8e57638a6c3f99e42b776ca66bba8cef48abff93))
* **simulator:** Google Pay on the aglose backend ([#761](https://github.com/yschimke/android-simulator/issues/761)) ([74fa862](https://github.com/yschimke/android-simulator/commit/74fa862534c135efcf9164c71a5c47850e811882))
* **simulator:** Google Play services on the aglose backend ([#752](https://github.com/yschimke/android-simulator/issues/752)) ([9d68329](https://github.com/yschimke/android-simulator/commit/9d68329d9a22e4ea385dcfe504e195a03c22c9c8))
* **simulator:** Health Services and other processes on the aglose backend ([#751](https://github.com/yschimke/android-simulator/issues/751)) ([a8986a5](https://github.com/yschimke/android-simulator/commit/a8986a5312b506ae29bf42f18cde9198f3d2ffea))
* **simulator:** launch options, databases and preferences on the aglose backend ([#756](https://github.com/yschimke/android-simulator/issues/756)) ([9480e1a](https://github.com/yschimke/android-simulator/commit/9480e1a9b0a4932279807eb2b8f72173dc783a16))
* **simulator:** let every page viewer set a watch's network ([#768](https://github.com/yschimke/android-simulator/issues/768)) ([54e2f0e](https://github.com/yschimke/android-simulator/commit/54e2f0e6be3d663feca63642c64979d9eb6187ee))
* **simulator:** live reload, and watch and TV sizes, on the aglose backend ([#773](https://github.com/yschimke/android-simulator/issues/773)) ([6005bf8](https://github.com/yschimke/android-simulator/commit/6005bf83aeb3ac2d3f7e750e849881e0d84f2eea))
* **simulator:** move the aglose backend to our Linux build 2026.12.23.3 ([#742](https://github.com/yschimke/android-simulator/issues/742)) ([d398bb1](https://github.com/yschimke/android-simulator/commit/d398bb1359c95ac1df53360c3770a516e222231d))
* **simulator:** move the aglose backend to our Linux build 2026.12.23.4 ([#743](https://github.com/yschimke/android-simulator/issues/743)) ([e2f25d6](https://github.com/yschimke/android-simulator/commit/e2f25d662e306b6e95f136e517c6b798b85c911d))
* **simulator:** named snapshots on the aglose backend ([#763](https://github.com/yschimke/android-simulator/issues/763)) ([5de6e39](https://github.com/yschimke/android-simulator/commit/5de6e394931e6ee1e55d332bcbf7d6668dc6d396))
* **simulator:** Nearby Connections on the aglose backend ([#766](https://github.com/yschimke/android-simulator/issues/766)) ([ea67697](https://github.com/yschimke/android-simulator/commit/ea676972447c1a9bc03446649f49d688cc9bc6c5))
* **simulator:** scenarios on the aglose backend ([#776](https://github.com/yschimke/android-simulator/issues/776)) ([e37a8e3](https://github.com/yschimke/android-simulator/commit/e37a8e36a3755d27e09f678acef513fb293783df))
* **simulator:** settings, shell, packages, pickers and process death on the aglose backend ([#747](https://github.com/yschimke/android-simulator/issues/747)) ([3b31194](https://github.com/yschimke/android-simulator/commit/3b31194d103f9e544899e668e35d1e5730c58c45))
* **simulator:** several apps on one device on the aglose backend ([#769](https://github.com/yschimke/android-simulator/issues/769)) ([43252b8](https://github.com/yschimke/android-simulator/commit/43252b8adaea44eceea0a7d3aff5f761a1f3f6a2))
* **simulator:** SMS codes and Play services location on the aglose backend ([#758](https://github.com/yschimke/android-simulator/issues/758)) ([238bea4](https://github.com/yschimke/android-simulator/commit/238bea4a0930563700d9f6aa1e18b14be6fdc1b3))
* **simulator:** the watch's own screens and notification replies on the aglose backend ([#748](https://github.com/yschimke/android-simulator/issues/748)) ([cacb8c8](https://github.com/yschimke/android-simulator/commit/cacb8c801ce8c54d309c01f5926f91260366975a))
* **simulator:** watch faces and complications on the aglose backend ([#750](https://github.com/yschimke/android-simulator/issues/750)) ([059db18](https://github.com/yschimke/android-simulator/commit/059db18db3167effe32fcbd9a103f88861825938))
* **simulator:** weather and a step goal on the aglose backend ([#745](https://github.com/yschimke/android-simulator/issues/745)) ([74ac374](https://github.com/yschimke/android-simulator/commit/74ac3740e53f0e461b98a7a81026b49c2377f149))
* **simulator:** widgets, headset, AI glasses and car apps on the aglose backend ([#754](https://github.com/yschimke/android-simulator/issues/754)) ([3c6e06f](https://github.com/yschimke/android-simulator/commit/3c6e06f74a13d2c75d3e1793086b7a1480364a60))


### Bug Fixes

* **simulator:** --cutout reaches apksim when it launches ([#762](https://github.com/yschimke/android-simulator/issues/762)) ([8228401](https://github.com/yschimke/android-simulator/commit/82284018591fa61a91091952ecf59fbbfc07eae9))
* **simulator:** a tile by its full component name on the aglose backend ([#749](https://github.com/yschimke/android-simulator/issues/749)) ([b33cbfd](https://github.com/yschimke/android-simulator/commit/b33cbfd7819324e82248771eae7c4cefe5d2ed7e))
* **simulator:** never delete a file a backup is pointed at ([#767](https://github.com/yschimke/android-simulator/issues/767)) ([2e7038a](https://github.com/yschimke/android-simulator/commit/2e7038a6b10c6ddec2de295969e802311e7fa8a0))
* **simulator:** one device per id in Google Home on the aglose backend ([#772](https://github.com/yschimke/android-simulator/issues/772)) ([800e9aa](https://github.com/yschimke/android-simulator/commit/800e9aa8fd308e9562681e86945ebb68372b0311))
* **simulator:** several apps on an aglose device: checked commands, http and toasts by app, restart ([#771](https://github.com/yschimke/android-simulator/issues/771)) ([af49e18](https://github.com/yschimke/android-simulator/commit/af49e18a2be82d6843b42782a051eda34a3478ee))
* **wear:** send the right PendingIntent for each tap in a widget ([#740](https://github.com/yschimke/android-simulator/issues/740)) ([31630c9](https://github.com/yschimke/android-simulator/commit/31630c955a638965d8bd3838ddce4861706b6fb2))

## [1.27.0](https://github.com/yschimke/android-simulator/compare/v1.26.0...v1.27.0) (2026-12-23)


### Features

* **simulator:** allow each remote adb session in the browser, not with the operator's token ([#736](https://github.com/yschimke/android-simulator/issues/736)) ([5427832](https://github.com/yschimke/android-simulator/commit/542783202defb33f14f31a305c66c1e1adc788c6))
* **simulator:** move the aglose backend to our Linux build 2026.12.23.2 ([#735](https://github.com/yschimke/android-simulator/issues/735)) ([a4a8df6](https://github.com/yschimke/android-simulator/commit/a4a8df65f7ee6ca60cb19e2283f62d593c1ec173))


### Bug Fixes

* close an adb connection that arrives as its session ends ([#732](https://github.com/yschimke/android-simulator/issues/732)) ([9c10cb7](https://github.com/yschimke/android-simulator/commit/9c10cb75d24fed7aaf3294c5c2c5c34b0bb3f6fd))
* **simulator:** start shrunk apps whose Guava clashes with the simulator's at API 37 ([#733](https://github.com/yschimke/android-simulator/issues/733)) ([03767c1](https://github.com/yschimke/android-simulator/commit/03767c13dd323b9167fe5c4ba96213d2ca69eda5))
* **wear:** lay out a large widget as large whatever its provider XML is called ([#737](https://github.com/yschimke/android-simulator/issues/737)) ([a1aa403](https://github.com/yschimke/android-simulator/commit/a1aa40356b876e7186bfcc7b88f97aed962387b4))
* **wear:** send a widget's PendingIntent when it is tapped ([#738](https://github.com/yschimke/android-simulator/issues/738)) ([366abf8](https://github.com/yschimke/android-simulator/commit/366abf8fbafac7bf71458c670c3cb84994c61187))

## [1.26.0](https://github.com/yschimke/android-simulator/compare/v1.25.0...v1.26.0) (2026-12-23)


### Features

* **cli:** run ordinary launches on aglose's apksim with --backend aglose ([#731](https://github.com/yschimke/android-simulator/issues/731)) ([99f733c](https://github.com/yschimke/android-simulator/commit/99f733c880cb692989ef1aa4e909f9d06f53f4d0))
* connect adb to a hosted session with `remote adb` ([#730](https://github.com/yschimke/android-simulator/issues/730)) ([21ec43c](https://github.com/yschimke/android-simulator/commit/21ec43c9794ec27c1e37642593713a5ddba02e53))
* **service:** run the simulator service yourself, with Docker Compose or the archives ([#729](https://github.com/yschimke/android-simulator/issues/729)) ([77a004c](https://github.com/yschimke/android-simulator/commit/77a004c7a0f878598d18e39084c910d2fc67bb0c))


### Bug Fixes

* **cli:** let Maestro and Appium run again and again on one device ([#727](https://github.com/yschimke/android-simulator/issues/727)) ([c44085f](https://github.com/yschimke/android-simulator/commit/c44085f036351fafb3c132e1233bc99383d525dd))

## [1.25.0](https://github.com/yschimke/android-simulator/compare/v1.24.0...v1.25.0) (2026-12-23)


### Features

* **cli:** mirror the screen as H.264, so scrcpy works ([#725](https://github.com/yschimke/android-simulator/issues/725)) ([d04e23c](https://github.com/yschimke/android-simulator/commit/d04e23c2c6cfa32371cb4e5bc7adb4e043eec16a))
* **cli:** run app_process servers, so uiautomator2 and mobile-mcp work ([#723](https://github.com/yschimke/android-simulator/issues/723)) ([1a3a32f](https://github.com/yschimke/android-simulator/commit/1a3a32f91fa6fede4e21ab80bfe865fb2beb5a44))
* **cli:** run Maestro and Appium against the adb device ([#719](https://github.com/yschimke/android-simulator/issues/719)) ([822d00e](https://github.com/yschimke/android-simulator/commit/822d00e542219bd67cd2e8819a67b530f2290d43))
* **cli:** start activities, read the log and share raw frames in the aglose bridge ([#722](https://github.com/yschimke/android-simulator/issues/722)) ([7aa3ac5](https://github.com/yschimke/android-simulator/commit/7aa3ac591fab613cc3761cd72573d1cbb87eba58))
* **native:** run APKs' own libraries on the ELF loader by default on Linux ([#726](https://github.com/yschimke/android-simulator/issues/726)) ([569a626](https://github.com/yschimke/android-simulator/commit/569a626b0955dc6dca7730dea7ac099f539b08d9))
* **native:** run games, Flutter plugins and JNA apps on the ELF loader on Linux ([#717](https://github.com/yschimke/android-simulator/issues/717)) ([343fee9](https://github.com/yschimke/android-simulator/commit/343fee91ec2c5250c9b1b62cdd395b82ae2e8199))

## [1.24.0](https://github.com/yschimke/android-simulator/compare/v1.23.0...v1.24.0) (2026-12-23)


### Features

* **cli:** answer device and system commands in the aglose bridge ([#714](https://github.com/yschimke/android-simulator/issues/714)) ([ede33d1](https://github.com/yschimke/android-simulator/commit/ede33d1347f7ed2384baf7ae6f644550068b33c6))
* **cli:** run a helper APK's instrumentation beside the app on the adb device ([#712](https://github.com/yschimke/android-simulator/issues/712)) ([18b67f0](https://github.com/yschimke/android-simulator/commit/18b67f06f2ea37498dc6a71ae84fd7de74df4c22))
* **cli:** try aglose's apksim as an experimental backend ([#710](https://github.com/yschimke/android-simulator/issues/710)) ([b7739fe](https://github.com/yschimke/android-simulator/commit/b7739fe50162167c64860bb6a86e98170e62d618))
* **firebase:** sign in to apps with Firebase Auth on the built-in emulator by default ([#721](https://github.com/yschimke/android-simulator/issues/721)) ([925f957](https://github.com/yschimke/android-simulator/commit/925f957b831bdb468180a4056c9d31172a38e6fa))
* **genai:** answer on-device model prompts with rules, or a model sessions share ([#711](https://github.com/yschimke/android-simulator/issues/711)) ([a37c0f8](https://github.com/yschimke/android-simulator/commit/a37c0f80cc4d5da32bd16de791aad09e2dfd0444))
* **service:** let a project's PR builds start on the built-in Firebase Auth emulator ([#716](https://github.com/yschimke/android-simulator/issues/716)) ([291a6ee](https://github.com/yschimke/android-simulator/commit/291a6ee3e24ab0c04daef14a2e1559f1bba9de65))


### Bug Fixes

* **cli:** keep a helper APK's databases and preferences out of the app's ([#718](https://github.com/yschimke/android-simulator/issues/718)) ([7984f24](https://github.com/yschimke/android-simulator/commit/7984f2471a327cc001ab7b34e008099ab3310f8e))
* **native:** pin the ELF loader release built from the current sources ([#715](https://github.com/yschimke/android-simulator/issues/715)) ([5cf7d41](https://github.com/yschimke/android-simulator/commit/5cf7d4126a0035a7eafbd0eebd42a57c5d73ef0a))

## [1.23.0](https://github.com/yschimke/android-simulator/compare/v1.22.0...v1.23.0) (2026-12-23)


### Features

* answer ML Kit's on-device model and find an app's own App Functions ([#703](https://github.com/yschimke/android-simulator/issues/703)) ([246f567](https://github.com/yschimke/android-simulator/commit/246f567b94a2f9f0caa1eb15cd9df184eb1d19d4))
* **firebase:** keep apps off the real Firebase by default ([#704](https://github.com/yschimke/android-simulator/issues/704)) ([9aabe3d](https://github.com/yschimke/android-simulator/commit/9aabe3d89403bbd403e9aaddcef8ebef659d3aed))
* **launcher:** a Widgets control panel to add, size and configure home screen widgets ([#706](https://github.com/yschimke/android-simulator/issues/706)) ([e901196](https://github.com/yschimke/android-simulator/commit/e9011966c30951dc39cc49fdcca5e3a592ba85d1))
* **native:** run React Native apps on the ELF loader when asked ([#708](https://github.com/yschimke/android-simulator/issues/708)) ([e8bff4f](https://github.com/yschimke/android-simulator/commit/e8bff4f6c1e2bb61a18a952f9e6c01058b20681a))
* **service:** accept every repository of an account for PR builds ([#702](https://github.com/yschimke/android-simulator/issues/702)) ([23c3043](https://github.com/yschimke/android-simulator/commit/23c30437c834e9d31d924710ef320e6aa5d37330))
* **service:** natural scrolling and pinch on the simulator page ([#705](https://github.com/yschimke/android-simulator/issues/705)) ([a8a33f1](https://github.com/yschimke/android-simulator/commit/a8a33f17f20459e6b4cbe709a5d8f7950b21fd8e))


### Bug Fixes

* **genai:** give prompts asked at once their own ids ([#709](https://github.com/yschimke/android-simulator/issues/709)) ([b2c1fc2](https://github.com/yschimke/android-simulator/commit/b2c1fc2b958683958d5312eeea42b5daf6d19b84))

## [1.22.0](https://github.com/yschimke/android-simulator/compare/v1.21.0...v1.22.0) (2026-12-22)


### Features

* **launch:** run APK native libraries on Apple silicon Macs, with OpenGL ES and sound ([#694](https://github.com/yschimke/android-simulator/issues/694)) ([73a64b4](https://github.com/yschimke/android-simulator/commit/73a64b4f831625dcda775b27bc3ca05e3dfcf0c2))
* **service:** hold Shift on the index to start the watch without its phone ([#695](https://github.com/yschimke/android-simulator/issues/695)) ([a983e74](https://github.com/yschimke/android-simulator/commit/a983e74c789c0da0fb9e53473a749024d28af257))
* **simulator:** let an agent join a session a person has open ([#691](https://github.com/yschimke/android-simulator/issues/691)) ([b7f2e68](https://github.com/yschimke/android-simulator/commit/b7f2e687d130ddfcf4c18e0f2fda751fb6860b6a))
* **wear:** show widgets on pages of their own, as Wear OS 7 does ([#690](https://github.com/yschimke/android-simulator/issues/690)) ([c9c648b](https://github.com/yschimke/android-simulator/commit/c9c648bf8c7c822419345680b448ac1d025c20b9))
* **wear:** take the updates an app asks for its tiles and widgets ([#693](https://github.com/yschimke/android-simulator/issues/693)) ([214d2d4](https://github.com/yschimke/android-simulator/commit/214d2d4b91a5ad9bfa933ac9be3f8a31356a0317))

## [1.21.0](https://github.com/yschimke/android-simulator/compare/v1.20.0...v1.21.0) (2026-12-22)


### Features

* **firebase:** built-in Auth emulator, switchable in a running session ([#689](https://github.com/yschimke/android-simulator/issues/689)) ([9b5c8cd](https://github.com/yschimke/android-simulator/commit/9b5c8cde4e46d4e1d4cecff3871c7bd63fb1a835))
* **service:** start an app by clicking its display on the index ([#687](https://github.com/yschimke/android-simulator/issues/687)) ([47b18d2](https://github.com/yschimke/android-simulator/commit/47b18d2fee28ae59f17d6ca72f6c3c40bf62d212))
* **wear:** show widgets as compatibility tiles at the frame a watch gives them ([#684](https://github.com/yschimke/android-simulator/issues/684)) ([65b440e](https://github.com/yschimke/android-simulator/commit/65b440ef72f53085b77fd1952bbd4305f41518ee))


### Bug Fixes

* **wear:** list the operations the latest watch renderer has ([#688](https://github.com/yschimke/android-simulator/issues/688)) ([dc1d912](https://github.com/yschimke/android-simulator/commit/dc1d9124e2cb46949abeb9e2eed85bd38afd3323))
* **wear:** match widget tiles to Wear OS 7's emulator ([#686](https://github.com/yschimke/android-simulator/issues/686)) ([2d54e1e](https://github.com/yschimke/android-simulator/commit/2d54e1e087e00eca7024714850e226418fe964a7))

## [1.20.0](https://github.com/yschimke/android-simulator/compare/v1.19.0...v1.20.0) (2026-12-21)


### Performance Improvements

* **service:** cut host launch overhead and expose full phase breakdown ([#681](https://github.com/yschimke/android-simulator/issues/681)) ([359d132](https://github.com/yschimke/android-simulator/commit/359d132c1f85ff9994bad8b71311342cf39d2195))

## [1.19.0](https://github.com/yschimke/android-simulator/compare/v1.18.0...v1.19.0) (2026-12-21)


### Bug Fixes

* **host:** skip app setup during StandbyWarmup so pooled watch BridgingManager and DataLayer work ([#679](https://github.com/yschimke/android-simulator/issues/679)) ([63668a2](https://github.com/yschimke/android-simulator/commit/63668a2dc9b6d27e14ce1f49d483f993a437adba))
* initialize ProfilingServiceManager on API 35+ and surface fatal stderr hints on /status ([#677](https://github.com/yschimke/android-simulator/issues/677)) ([ffd7349](https://github.com/yschimke/android-simulator/commit/ffd73495b96252e1ec27e03f730d1233f1509987))


### Performance Improvements

* **apksim:** add mmap v2 pack index and skip DEX decompression when prebuilt packs are ready ([#680](https://github.com/yschimke/android-simulator/issues/680)) ([73253d1](https://github.com/yschimke/android-simulator/commit/73253d16944e68d859276d13290416819e1e79a3))

## [1.18.0](https://github.com/yschimke/android-simulator/compare/v1.17.0...v1.18.0) (2026-12-21)


### Bug Fixes

* **service:** skip deferred devices in upfront prepare and record startDevice outcomes on /status ([#675](https://github.com/yschimke/android-simulator/issues/675)) ([8c94057](https://github.com/yschimke/android-simulator/commit/8c94057caf85ddc361b078e7afe684ceafa09022))

## [1.17.0](https://github.com/yschimke/android-simulator/compare/v1.16.0...v1.17.0) (2026-12-21)


### Features

* **datalayer:** add standalone zero-dependency Rust sim-transport/1 broker ([#674](https://github.com/yschimke/android-simulator/issues/674)) ([d816476](https://github.com/yschimke/android-simulator/commit/d816476213e71a9d26481089152c115e07c04288))
* **launch:** pool secondary devices in paired sessions via multi-socket DataLayerHub ([#673](https://github.com/yschimke/android-simulator/issues/673)) ([15a818c](https://github.com/yschimke/android-simulator/commit/15a818c4ef08642121c1c650c1a683e52850e339))
* pool paired-app launches, match AOT heap, and expose runtime/launch diagnostics on /status ([#670](https://github.com/yschimke/android-simulator/issues/670)) ([68ade00](https://github.com/yschimke/android-simulator/commit/68ade00e0b15fc6d666959ccf27fd4e62e6ee2d1))
* port offline FrameworkFlattener (android-all-flat-37.jar) and pre-bake in sim-guest ([#671](https://github.com/yschimke/android-simulator/issues/671)) ([3d294ab](https://github.com/yschimke/android-simulator/commit/3d294ab846053a52368f255f9cc0d564beba9592))
* **service:** hide Android API level selector by default ([#668](https://github.com/yschimke/android-simulator/issues/668)) ([989efd7](https://github.com/yschimke/android-simulator/commit/989efd7a89b312e0994b90de61b629d58386c4ae))


### Bug Fixes

* **launch:** preserve JVM pooling for apps with secondary processes ([#672](https://github.com/yschimke/android-simulator/issues/672)) ([8149783](https://github.com/yschimke/android-simulator/commit/81497837b7cc96c2c1553dad86a4734d2780afd3))

## [1.16.0](https://github.com/yschimke/android-simulator/compare/v1.15.0...v1.16.0) (2026-12-21)


### Features

* enable singleShadowMap in pooled/AOT, default computeFrames=false, and prebuild read-only .pack caches for jailed launches ([#666](https://github.com/yschimke/android-simulator/issues/666)) ([6095ae5](https://github.com/yschimke/android-simulator/commit/6095ae5b9dad37c7e0e45c1522cad30016d58379))

## [1.15.0](https://github.com/yschimke/android-simulator/compare/v1.14.0...v1.15.0) (2026-12-20)


### Bug Fixes

* set sandbox context classloader in StandbyWarmup and mount AOT cache in bwrap jails ([#664](https://github.com/yschimke/android-simulator/issues/664)) ([4c7b805](https://github.com/yschimke/android-simulator/commit/4c7b8053efffd1008ef30fa145d1984ec8fdbf8f))

## [1.14.0](https://github.com/yschimke/android-simulator/compare/v1.13.0...v1.14.0) (2026-12-20)


### Bug Fixes

* pass offline Robolectric properties into --train-aot ([#662](https://github.com/yschimke/android-simulator/issues/662)) ([5eed643](https://github.com/yschimke/android-simulator/commit/5eed6435acdc668c8090fb4c8afc0f45f8967abc))

## [1.13.0](https://github.com/yschimke/android-simulator/compare/v1.12.0...v1.13.0) (2026-12-20)


### Features

* add simulator/aglose-apksim module for lazy DEX translation on API 37 ([#658](https://github.com/yschimke/android-simulator/issues/658)) ([7797d0d](https://github.com/yschimke/android-simulator/commit/7797d0dac72965907ee20b20040d2faf174f2365))
* enable JDK 24 Project Leyden AOT cache by default and upgrade sim-guest ([#661](https://github.com/yschimke/android-simulator/issues/661)) ([2b1af31](https://github.com/yschimke/android-simulator/commit/2b1af31bbba928acf353f3002c818b3dbdcdbe4b))

## [1.12.0](https://github.com/yschimke/android-simulator/compare/v1.11.0...v1.12.0) (2026-12-20)


### Bug Fixes

* **deps:** update rc-players to 4.15.0 ([#651](https://github.com/yschimke/android-simulator/issues/651)) ([099f57f](https://github.com/yschimke/android-simulator/commit/099f57fb4d2ebb6dac32a87981765682b120f1ce))
* **deps:** update rc-players to 4.16.0 ([#653](https://github.com/yschimke/android-simulator/issues/653)) ([43b2de8](https://github.com/yschimke/android-simulator/commit/43b2de8645b5d0410837cee6dac92dc076322fa3))
* **security:** harden emulator console, self-update, proxy, and service handoffs ([#655](https://github.com/yschimke/android-simulator/issues/655)) ([64e13cd](https://github.com/yschimke/android-simulator/commit/64e13cd7c7f5da306fc0449109713e4d9dd9af32))
* **simulator:** avoid GRTE JDKs and fall back when libbionicloader.so fails to load ([#657](https://github.com/yschimke/android-simulator/issues/657)) ([b87dcf1](https://github.com/yschimke/android-simulator/commit/b87dcf12acbe6d45b0c2bcef6d35992e1f5d0698))
* **simulator:** shadow android.net.DnsResolver for OkHttp 5 AndroidDns ([#656](https://github.com/yschimke/android-simulator/issues/656)) ([86adc3a](https://github.com/yschimke/android-simulator/commit/86adc3a8a338479219d6b5c6fae177a055130236))

## [1.11.0](https://github.com/yschimke/android-simulator/compare/v1.10.0...v1.11.0) (2026-12-17)


### Bug Fixes

* **deps:** update AndroidX Remote Compose to 1.0.0-alpha26 and Glance Wear to 1.0.0-alpha25 ([#649](https://github.com/yschimke/android-simulator/issues/649)) ([52e2115](https://github.com/yschimke/android-simulator/commit/52e2115ce978eeb982088489ac0ba4bf016b1073))

## [1.10.0](https://github.com/yschimke/android-simulator/compare/v1.9.0...v1.10.0) (2026-12-17)


### Bug Fixes

* **simulator:** Credential Manager, Block Store and Restore Credentials on a watch answer as Wear OS 6 ([#645](https://github.com/yschimke/android-simulator/issues/645)) ([f409f6b](https://github.com/yschimke/android-simulator/commit/f409f6b70b02a92d6bf61c46276d517047673146))
* **simulator:** location, activity recognition and Nearby refuse an app without their permissions ([#641](https://github.com/yschimke/android-simulator/issues/641)) ([444c009](https://github.com/yschimke/android-simulator/commit/444c009f743a5c987ed2a31dac83e735e3594185))
* **simulator:** Play services APIs a watch lacks fail as on Wear OS 6 ([#646](https://github.com/yschimke/android-simulator/issues/646)) ([2596abc](https://github.com/yschimke/android-simulator/commit/2596abc59fed1bf034ea5f20292d94e89dd04e64))
* **simulator:** the code scanner's error says what Play services says ([#643](https://github.com/yschimke/android-simulator/issues/643)) ([93bc7d9](https://github.com/yschimke/android-simulator/commit/93bc7d960c64fa9057c62b46c43be366362b0f7b))
* **simulator:** the Wear Data Layer's limits and status codes match Play services ([#644](https://github.com/yschimke/android-simulator/issues/644)) ([24f6ca7](https://github.com/yschimke/android-simulator/commit/24f6ca761d0378512ac55acd1ceeebbfeddefeea))

## [1.9.0](https://github.com/yschimke/android-simulator/compare/v1.8.0...v1.9.0) (2026-12-16)


### Features

* **crawl:** add --backend apksim, driving the bridge with --keep-alive ([#631](https://github.com/yschimke/android-simulator/issues/631)) ([9cb26ef](https://github.com/yschimke/android-simulator/commit/9cb26efbd837cdf9dddcbc4ee36cb117fcaca3a7))
* **simulator:** a shots verb for golden screenshots of an app's screens ([#620](https://github.com/yschimke/android-simulator/issues/620)) ([0774419](https://github.com/yschimke/android-simulator/commit/07744191b89f134db77a7cd6f370481d1bea5795))
* **simulator:** android-simulator crawl, a sitemap of an app with no test code ([#624](https://github.com/yschimke/android-simulator/issues/624)) ([5b30f5d](https://github.com/yschimke/android-simulator/commit/5b30f5d493a1fb5b27ec02ae970ce5cd835047a5))
* **simulator:** Google Password Manager as the passkey provider ([#629](https://github.com/yschimke/android-simulator/issues/629)) ([9eab262](https://github.com/yschimke/android-simulator/commit/9eab262e55cb9dd5fd785abef8644f5fa29bb740))
* **simulator:** pair an apksim device over the Wear Data Layer, behind --experimental ([#628](https://github.com/yschimke/android-simulator/issues/628)) ([1b39c4c](https://github.com/yschimke/android-simulator/commit/1b39c4ce669f0800dca507b974c52938e1fd42ab))
* **simulator:** prepareGetCredential, Sign in with Google refusals, providers' clear ([#633](https://github.com/yschimke/android-simulator/issues/633)) ([8f2cb65](https://github.com/yschimke/android-simulator/commit/8f2cb650d73980c9949b71888b82fb69a277b087))
* **simulator:** report an ANR with the main thread's stack ([#623](https://github.com/yschimke/android-simulator/issues/623)) ([9650929](https://github.com/yschimke/android-simulator/commit/9650929a7064c044c558d1408eb15c43387aac86))
* **simulator:** restart an apksim app from the bridge, for crawl ([#627](https://github.com/yschimke/android-simulator/issues/627)) ([6a4c9fa](https://github.com/yschimke/android-simulator/commit/6a4c9fa9d695a6479d805ba78a80a28c14d6cce9))
* **simulator:** serviceStubs lists the system-service calls nothing answered ([#621](https://github.com/yschimke/android-simulator/issues/621)) ([8136680](https://github.com/yschimke/android-simulator/commit/8136680b0082e27ff648ff85a7cc38d40a1f1372))
* **simulator:** third-party credential providers ([#632](https://github.com/yschimke/android-simulator/issues/632)) ([cbc630b](https://github.com/yschimke/android-simulator/commit/cbc630b41d5595a20d9e727ee6ff564f2295e71a))


### Bug Fixes

* **simulator:** appUpdateInfo's availableVersionCode with no update, as Play answers ([#637](https://github.com/yschimke/android-simulator/issues/637)) ([a49176a](https://github.com/yschimke/android-simulator/commit/a49176aa6db78d7d8c2d5d763b5bd8c9b09b44c3))
* **simulator:** authorize asks for consent first, and the phone number hint answers ([#639](https://github.com/yschimke/android-simulator/issues/639)) ([70dafdc](https://github.com/yschimke/android-simulator/commit/70dafdc586a54e300b279c3cf8f8dbc3556163ac))
* **simulator:** Block Store's limits and Play services' version, as on an emulator ([#634](https://github.com/yschimke/android-simulator/issues/634)) ([1e2be22](https://github.com/yschimke/android-simulator/commit/1e2be22131c055cd16672e94197832ede995bfb3))
* **simulator:** fused location is unavailable until the app asks for a location ([#638](https://github.com/yschimke/android-simulator/issues/638)) ([0d43436](https://github.com/yschimke/android-simulator/commit/0d43436c2575639394e2ac53c0f9cd77b4eeb10a))
* **simulator:** load an APK's linked libraries' JNI_OnLoad only when asked for by name ([#622](https://github.com/yschimke/android-simulator/issues/622)) ([086a56b](https://github.com/yschimke/android-simulator/commit/086a56b0af9140db7160d90d1ebe37cdcc3ec9e9))
* **simulator:** SMS Retriever and User Consent hear incoming messages ([#636](https://github.com/yschimke/android-simulator/issues/636)) ([fe451f9](https://github.com/yschimke/android-simulator/commit/fe451f96e208040632a107e96021103a9890efeb))
* **simulator:** TrustedTime from an activity, and its latest time signal ([#635](https://github.com/yschimke/android-simulator/issues/635)) ([663862c](https://github.com/yschimke/android-simulator/commit/663862ca6b0f989c5bc0eb9841bb900217006583))

## [1.8.0](https://github.com/yschimke/android-simulator/compare/v1.7.0...v1.8.0) (2026-12-15)


### Bug Fixes

* **simulator:** match Restore Credentials to Play services 26.48.32 ([#619](https://github.com/yschimke/android-simulator/issues/619)) ([c068123](https://github.com/yschimke/android-simulator/commit/c06812321701709d9c8590c9a1fa13fefa974ec8))

## [1.7.0](https://github.com/yschimke/android-simulator/compare/v1.6.0...v1.7.0) (2026-12-15)


### Features

* **simulator:** Restore Credentials largeBlob, and Play services 26.48 ([#618](https://github.com/yschimke/android-simulator/issues/618)) ([7c63757](https://github.com/yschimke/android-simulator/commit/7c63757c1bcb0e942752ea4adf688139219da9df))
* **simulator:** run an activity in the process it declares ([#608](https://github.com/yschimke/android-simulator/issues/608)) ([cdd3cf9](https://github.com/yschimke/android-simulator/commit/cdd3cf9ac9b54b6ef920384d16386f81261f61fc))


### Bug Fixes

* **simulator:** ordered broadcasts by priority across apps, MediaStore owner by visibility, and a provider's FileNotFoundException ([#607](https://github.com/yschimke/android-simulator/issues/607)) ([a290e32](https://github.com/yschimke/android-simulator/commit/a290e323c69f4fb5afdf3825e341363bcd162574))
* **simulator:** run cross-process provider calls on a binder thread, and android:multiprocess providers in the caller ([#606](https://github.com/yschimke/android-simulator/issues/606)) ([9b2fb3a](https://github.com/yschimke/android-simulator/commit/9b2fb3a80b794fe0444e3e91fe978a00e6f23d11))

## [1.6.0](https://github.com/yschimke/android-simulator/compare/v1.5.0...v1.6.0) (2026-12-14)


### Features

* **host:** capture the frames that change between two events ([#603](https://github.com/yschimke/android-simulator/issues/603)) ([46ebf66](https://github.com/yschimke/android-simulator/commit/46ebf66964a419754022d5160f5917f4d19ef615))


### Bug Fixes

* **cli:** stop waits for the session to go, and start waits out a stopping one ([#604](https://github.com/yschimke/android-simulator/issues/604)) ([ac881ad](https://github.com/yschimke/android-simulator/commit/ac881ad042d3f59a6d049403a0334c4a9ce0d04e))
* **firebase:** apply --state Remote Config before Application.onCreate ([#600](https://github.com/yschimke/android-simulator/issues/600)) ([6106065](https://github.com/yschimke/android-simulator/commit/6106065e9caa530e6ebfb19e5d03c721cac879e1))
* **host:** time Robolectric's simulator loop by the host's clock ([#601](https://github.com/yschimke/android-simulator/issues/601)) ([bc5bdcd](https://github.com/yschimke/android-simulator/commit/bc5bdcd2f41d732ce7c0d47ae39846332a8fe90c))

## [1.5.0](https://github.com/yschimke/android-simulator/compare/v1.4.0...v1.5.0) (2026-12-14)


### Bug Fixes

* **core:** stop reporting a short Compose text as overflowing its width ([#597](https://github.com/yschimke/android-simulator/issues/597)) ([a14986f](https://github.com/yschimke/android-simulator/commit/a14986f6f6779b74a59752f9e8b660f9b6133707))

## [1.4.0](https://github.com/yschimke/android-simulator/compare/v1.3.0...v1.4.0) (2026-12-13)


### Features

* **client:** pass the host's USB drive and Bluetooth device through to the simulated phone ([#595](https://github.com/yschimke/android-simulator/issues/595)) ([bd103ef](https://github.com/yschimke/android-simulator/commit/bd103efa25baf3308cc8f299322dfa7e0d86fcb3))
* **cli:** reach a mounted USB volume at /storage/&lt;uuid&gt; from the virtual ADB device ([#596](https://github.com/yschimke/android-simulator/issues/596)) ([97eadc6](https://github.com/yschimke/android-simulator/commit/97eadc6cc19551951a0e35dc3531ad4cc37b4d3d))


### Bug Fixes

* **service:** list one build per commit, and show a PR build's title and links ([#593](https://github.com/yschimke/android-simulator/issues/593)) ([4f02e55](https://github.com/yschimke/android-simulator/commit/4f02e553ac84bd5d9588a7c7da3eb5015c182a7e))

## [1.3.0](https://github.com/yschimke/android-simulator/compare/v1.2.0...v1.3.0) (2026-12-13)


### Bug Fixes

* **cli:** add --version/-V, reject unknown options, and fix macOS bundle version ([#591](https://github.com/yschimke/android-simulator/issues/591)) ([6d288b0](https://github.com/yschimke/android-simulator/commit/6d288b028b65f5b038dc79617467daf9b292e087))

## [1.2.0](https://github.com/yschimke/android-simulator/compare/v1.1.0...v1.2.0) (2026-12-12)


### Bug Fixes

* **release:** create apt's cache in the sim guest before filling it ([#589](https://github.com/yschimke/android-simulator/issues/589)) ([29dc415](https://github.com/yschimke/android-simulator/commit/29dc4157cc3e26c75da0fd7b131946f508a677a0))
* **release:** download the sim guest's packages on the runner ([#587](https://github.com/yschimke/android-simulator/issues/587)) ([aa42cf9](https://github.com/yschimke/android-simulator/commit/aa42cf9c703125681e6deaea8bbc3ae146f2dc15))
* **release:** give the sim guest build a resolver its appliance can reach ([#585](https://github.com/yschimke/android-simulator/issues/585)) ([0f7d264](https://github.com/yschimke/android-simulator/commit/0f7d264c4936974c286e17ffe1e3d7ed95b56a9d))
* **release:** use the archive keyring Debian 13 ships ([#588](https://github.com/yschimke/android-simulator/issues/588)) ([13ec90c](https://github.com/yschimke/android-simulator/commit/13ec90ca2689abfc0659cd933e4150cd42df87b2))

## [1.1.0](https://github.com/yschimke/android-simulator/compare/v1.0.0...v1.1.0) (2026-12-12)


### Features

* **service:** attach the sim guest's base image to each release ([#584](https://github.com/yschimke/android-simulator/issues/584)) ([6d71072](https://github.com/yschimke/android-simulator/commit/6d710720b106743b0874b9bfe38a736fa81d4b4e))


### Bug Fixes

* release-please bumps the minor version for every release ([#581](https://github.com/yschimke/android-simulator/issues/581)) ([23b1cd4](https://github.com/yschimke/android-simulator/commit/23b1cd44c7cd452f76c2e446325e816b82a8fa25))
* **simulator:** record elevation shadows and surfaces beneath a window in display lists ([#583](https://github.com/yschimke/android-simulator/issues/583)) ([9fca05b](https://github.com/yschimke/android-simulator/commit/9fca05bda4db98da0008669a011254c0ee064f28))

## [1.0.0](https://github.com/yschimke/android-simulator/compare/v0.49.0...v1.0.0) (2026-12-12)


### ⚠ BREAKING CHANGES

* publish sim-device-bus/1, the device bus envelope and op catalogue ([#566](https://github.com/yschimke/android-simulator/issues/566))

### Features

* a plain-Python device-bus node, run against the real world ([#575](https://github.com/yschimke/android-simulator/issues/575)) ([eb539f3](https://github.com/yschimke/android-simulator/commit/eb539f3cd2dd162b27e585f0b9211787735cc7f9))
* android-values/1 for every device-bus value and the activity frame ([#572](https://github.com/yschimke/android-simulator/issues/572)) ([7bc2631](https://github.com/yschimke/android-simulator/commit/7bc2631bab28467a83bd7d495d28ca5530faa33a))
* every device has its world by default ([#577](https://github.com/yschimke/android-simulator/issues/577)) ([afab148](https://github.com/yschimke/android-simulator/commit/afab148a38eeb69ed4b04f3544e8e83ce4decccb))
* negotiate parcel encodings in hello; binder-wire/1 between apps ([#571](https://github.com/yschimke/android-simulator/issues/571)) ([8f7482a](https://github.com/yschimke/android-simulator/commit/8f7482a5536894575a8a12982183fd77f2b73a69))
* publish sim-device-bus/1, the device bus envelope and op catalogue ([#566](https://github.com/yschimke/android-simulator/issues/566)) ([c419331](https://github.com/yschimke/android-simulator/commit/c419331f71a2e9dcef8b82d8cf49982cbb0e0da5))
* record the hubs' frames and check them against the wire contracts ([#573](https://github.com/yschimke/android-simulator/issues/573)) ([456868f](https://github.com/yschimke/android-simulator/commit/456868f9a806a7e2d2d65745eca76d3d722cb30c))
* sim-launch/1, one launch manifest per node ([#576](https://github.com/yschimke/android-simulator/issues/576)) ([b9ba930](https://github.com/yschimke/android-simulator/commit/b9ba9306b9ed4d10d193aa30d9eb6d5248ad6ab5))
* **simulator:** name Google Fonts in display lists for the player to fetch ([#574](https://github.com/yschimke/android-simulator/issues/574)) ([15e1082](https://github.com/yschimke/android-simulator/commit/15e1082e9e58328b77a9ff07dd4fe87888ad0534))
* the host can draw a phone status bar as a Remote Compose document ([#578](https://github.com/yschimke/android-simulator/issues/578)) ([25f3add](https://github.com/yschimke/android-simulator/commit/25f3add3d7e0979875b8793c251ceecfc1f6885e))


### Bug Fixes

* **core:** draw an app's own font as its glyph outlines in display lists ([#564](https://github.com/yschimke/android-simulator/issues/564)) ([7483e7a](https://github.com/yschimke/android-simulator/commit/7483e7a9a0e42e898b995a2b365d603066eb6dfd))
* **core:** embed an app's own font in RC documents instead of its outlines ([#569](https://github.com/yschimke/android-simulator/issues/569)) ([d7dbbb0](https://github.com/yschimke/android-simulator/commit/d7dbbb07a87730bcbf6ae84835f30958f538dfcb))
* **service:** stage rc-player-wasm 4.13.0, which fetches google: fonts ([#579](https://github.com/yschimke/android-simulator/issues/579)) ([cfb00a6](https://github.com/yschimke/android-simulator/commit/cfb00a6ba4da0a31ea017cd27af0b2a440991415))
* **simulator:** end a passed-on response at once when its far side closes ([#568](https://github.com/yschimke/android-simulator/issues/568)) ([34b542a](https://github.com/yschimke/android-simulator/commit/34b542a07acd2c928c66364a54872dc33779c79c))
* stop the shade and share sheet shots flaking on a scrollbar fade ([#580](https://github.com/yschimke/android-simulator/issues/580)) ([d5d6bc9](https://github.com/yschimke/android-simulator/commit/d5d6bc9231c8e55f38fedeb134c8421c374e8f6f))

## [0.49.0](https://github.com/yschimke/android-simulator/compare/v0.48.0...v0.49.0) (2026-12-12)


### Features

* one error object for failed requests on every bus ([#560](https://github.com/yschimke/android-simulator/issues/560)) ([daec625](https://github.com/yschimke/android-simulator/commit/daec625582e75882e49305af6c284b92abd44173))
* **simulator:** --fake-services unity answers Unity's analytics and remote settings ([#561](https://github.com/yschimke/android-simulator/issues/561)) ([8df0399](https://github.com/yschimke/android-simulator/commit/8df0399b8af17344dcaab063d3a2f3f6e31247a7))


### Bug Fixes

* **service:** wake RC streams on each new frame of their device ([#563](https://github.com/yschimke/android-simulator/issues/563)) ([d4beb26](https://github.com/yschimke/android-simulator/commit/d4beb262647cb463533c7d4fb3044cac28a0ceb0))

## [0.48.0](https://github.com/yschimke/android-simulator/compare/v0.47.0...v0.48.0) (2026-12-12)


### Features

* a custom view's own controls work in another app's shade ([#537](https://github.com/yschimke/android-simulator/issues/537)) ([26d16b7](https://github.com/yschimke/android-simulator/commit/26d16b76a3cf263a0aabd8c5aff77bd1e3880bb6))
* **bionic:** trace a native game's frame rate with ANDROID_SIMULATOR_TRACE=frames ([#543](https://github.com/yschimke/android-simulator/issues/543)) ([942399c](https://github.com/yschimke/android-simulator/commit/942399c9ffabbc658daee8d2bbb9dafbb766879c))
* bridge a paired phone's notifications to its watch between worlds ([#554](https://github.com/yschimke/android-simulator/issues/554)) ([2402a2e](https://github.com/yschimke/android-simulator/commit/2402a2e2404007a58190bf0aac9bdc8652d50582))
* **cast:** a receiver that fetches what it is loaded with ([#556](https://github.com/yschimke/android-simulator/issues/556)) ([3e182db](https://github.com/yschimke/android-simulator/commit/3e182db827e4390123c6d91b09851690522c1e29))
* **desktop:** decide a sandboxed app's hosts per session with --host-approval ([#547](https://github.com/yschimke/android-simulator/issues/547)) ([c353419](https://github.com/yschimke/android-simulator/commit/c3534194f0f43343287e6bd4963e6e48b6345931))
* notifications outlive their process through PendingIntent records in the world ([#541](https://github.com/yschimke/android-simulator/issues/541)) ([4daeb73](https://github.com/yschimke/android-simulator/commit/4daeb73685ba0acb67038d740dee953f85b37490))
* publish sim-transport/1; the hub routes frames by their to ([#552](https://github.com/yschimke/android-simulator/issues/552)) ([ba37084](https://github.com/yschimke/android-simulator/commit/ba37084b33b96726fd278818de8abf6c35cb4554))
* **scenario:** dump the simulator's threads at a scenario's first failed step ([#551](https://github.com/yschimke/android-simulator/issues/551)) ([efcc4b3](https://github.com/yschimke/android-simulator/commit/efcc4b3c9a9707dbf50e35d5475df71befc15cc3))
* **service:** let operators approve hosts in sim.coo.ee sessions ([#555](https://github.com/yschimke/android-simulator/issues/555)) ([97c5c84](https://github.com/yschimke/android-simulator/commit/97c5c84d6536d7988e343affe7314eb217b8e451))
* the device's battery, networks and clock are the world's ([#544](https://github.com/yschimke/android-simulator/issues/544)) ([4b11d62](https://github.com/yschimke/android-simulator/commit/4b11d62f9c864e366dcd143e0b11d39073523914))


### Bug Fixes

* **bionic:** run the Unity sample from its release APK, no licence needed ([#540](https://github.com/yschimke/android-simulator/issues/540)) ([860ae57](https://github.com/yschimke/android-simulator/commit/860ae57b3f54640a978638a23e23a0dd1a25137e))
* **cast:** the receiver follows redirects, checks the CORS origin, and keeps a load through play and pause ([#559](https://github.com/yschimke/android-simulator/issues/559)) ([cd836d3](https://github.com/yschimke/android-simulator/commit/cd836d3edec006fe27e695945bfb487d0cb8f64a))
* download android-all from Google's Maven Central mirror, retrying 429s ([#542](https://github.com/yschimke/android-simulator/issues/542)) ([d459ba8](https://github.com/yschimke/android-simulator/commit/d459ba8ce92fb25be4ed5e095dcfced23c1c69e7))
* make the RC and Wasm players match the device's pictures ([#538](https://github.com/yschimke/android-simulator/issues/538)) ([c555a8b](https://github.com/yschimke/android-simulator/commit/c555a8b7596469ee9cd492b6b36a89b3c3f0222e))
* **simulator:** backdrop blur and icon fonts in RC players; cache player Wasm ([#545](https://github.com/yschimke/android-simulator/issues/545)) ([a04a60e](https://github.com/yschimke/android-simulator/commit/a04a60ea0911c4a015b38fb471ddb01c85c357d0))
* **simulator:** start the simulated monotonic clock level with the host's ([#557](https://github.com/yschimke/android-simulator/issues/557)) ([d6b277e](https://github.com/yschimke/android-simulator/commit/d6b277e3614ac06b0b2839c36230cd14894c90c9))
* three flaky CI tests: lost frame requests, JDWP VMStart, WebView JavaScript switch ([#546](https://github.com/yschimke/android-simulator/issues/546)) ([1a72fdf](https://github.com/yschimke/android-simulator/commit/1a72fdf2ca2210394ca2630cd67d56c1c384c354))
* **webview:** titles, dark mode, notification grant and scenario taps from a Hotwire Native trial ([#553](https://github.com/yschimke/android-simulator/issues/553)) ([69e2416](https://github.com/yschimke/android-simulator/commit/69e24162f58e0bb97d5e6882b05522777c2b3449))


### Performance Improvements

* **service:** write the first RC document as the session comes up ([#558](https://github.com/yschimke/android-simulator/issues/558)) ([5e5628e](https://github.com/yschimke/android-simulator/commit/5e5628e50057e5b6b11d1e5b8534c2fdc374a971))
* **viewer:** fetch the Wasm player's files while the app launches ([#550](https://github.com/yschimke/android-simulator/issues/550)) ([c616adb](https://github.com/yschimke/android-simulator/commit/c616adb4d50e41a6691cb11df6793d91f7b83491))

## [0.47.0](https://github.com/yschimke/android-simulator/compare/v0.46.0...v0.47.0) (2026-12-12)


### Features

* **service:** a Storage tab for the app's preferences, DataStore and databases ([#534](https://github.com/yschimke/android-simulator/issues/534)) ([b73aef5](https://github.com/yschimke/android-simulator/commit/b73aef50c000a85250881c361bcca0ad8ddc9c0e))
* **simulator:** a React Native app's MMKV stores, offered only for React Native ([#536](https://github.com/yschimke/android-simulator/issues/536)) ([8a43cc3](https://github.com/yschimke/android-simulator/commit/8a43cc3ddbbc2ce63cb755a491be14b81e5f10d4))
* **simulator:** branch builds, build variants, large phone by default ([#535](https://github.com/yschimke/android-simulator/issues/535)) ([99714fb](https://github.com/yschimke/android-simulator/commit/99714fb8311242a3cb0ff2d8948e15a3f7cec95e))
* **simulator:** key converted APKs on an explicit converter version ([#531](https://github.com/yschimke/android-simulator/issues/531)) ([1d59ce3](https://github.com/yschimke/android-simulator/commit/1d59ce368abd25ed0ac8033b019fbb86c9b9ac4e))
* the shade lists every app's notifications (sim-sysui/1 step 3) ([#533](https://github.com/yschimke/android-simulator/issues/533)) ([be794cc](https://github.com/yschimke/android-simulator/commit/be794cce0fd44562a25465b7cdbe129d7a538407))
* world notifications service (sim-sysui/1 step 2) ([#530](https://github.com/yschimke/android-simulator/issues/530)) ([6d67156](https://github.com/yschimke/android-simulator/commit/6d671563658c10321a3ed2db52917f1adefbe463))

## [0.46.0](https://github.com/yschimke/android-simulator/compare/v0.45.0...v0.46.0) (2026-12-12)


### Features

* **service:** ready an app's own x86_64 libraries in the hosted simulator ([#526](https://github.com/yschimke/android-simulator/issues/526)) ([0c81193](https://github.com/yschimke/android-simulator/commit/0c81193a5cfa3d55f26dc32a656227996e958823))
* **simulator:** leak detection, StrictMode and network logcat without them in the APK ([#528](https://github.com/yschimke/android-simulator/issues/528)) ([977ab3c](https://github.com/yschimke/android-simulator/commit/977ab3c9a4821b92840e762adfc96ef66a7bc991))


### Bug Fixes

* **service:** keep sign-in for a week and conversions across releases ([#527](https://github.com/yschimke/android-simulator/issues/527)) ([066caac](https://github.com/yschimke/android-simulator/commit/066caac84363b13b0d3371f0839d4ffefbe295a0))

## [0.45.0](https://github.com/yschimke/android-simulator/compare/v0.44.0...v0.45.0) (2026-12-11)


### Features

* **simulator:** run LeakCanary: heap dumps, and no JUnit for app code ([#521](https://github.com/yschimke/android-simulator/issues/521)) ([d03955b](https://github.com/yschimke/android-simulator/commit/d03955b27c18aae6671acb21adcefac1a7c32437))


### Bug Fixes

* **service:** run React Native apps on their own x86_64 libraries in the hosted simulator ([#522](https://github.com/yschimke/android-simulator/issues/522)) ([dced0e2](https://github.com/yschimke/android-simulator/commit/dced0e25017b18c66fb5b06d498780e50f21d9b1))

## [0.44.0](https://github.com/yschimke/android-simulator/compare/v0.43.0...v0.44.0) (2026-12-11)


### Features

* draw the share sheet on phones ([#515](https://github.com/yschimke/android-simulator/issues/515)) ([08c2b38](https://github.com/yschimke/android-simulator/commit/08c2b3840389258961e89c0922d19192221d0c78))


### Bug Fixes

* dismiss the share sheet when its app leaves, and scroll its apps ([#517](https://github.com/yschimke/android-simulator/issues/517)) ([6b8e629](https://github.com/yschimke/android-simulator/commit/6b8e629d4493639b724d208c0807de848ab79a10))
* keep the CLI's stdout and stderr UTF-8 without a locale ([#518](https://github.com/yschimke/android-simulator/issues/518)) ([19ad59f](https://github.com/yschimke/android-simulator/commit/19ad59f8fb93b32a4b5642b1997a03e8a6375929))
* **simulator:** bound ImageReader.acquireLatestImage's drain loop ([#514](https://github.com/yschimke/android-simulator/issues/514)) ([8a45244](https://github.com/yschimke/android-simulator/commit/8a4524401fe0ad8a89c2430e30dca5eb5438f3cd))
* **simulator:** load React Native's merged libraries when R8 removed the mapping's interface ([#519](https://github.com/yschimke/android-simulator/issues/519)) ([ac5b4ca](https://github.com/yschimke/android-simulator/commit/ac5b4cad8c65839d806bbc922ba128ffa2992f83))

## [0.43.0](https://github.com/yschimke/android-simulator/compare/v0.42.0...v0.43.0) (2026-12-11)


### Features

* **bionic:** give native mixers an AAudio output that keeps time ([#506](https://github.com/yschimke/android-simulator/issues/506)) ([bac60e7](https://github.com/yschimke/android-simulator/commit/bac60e7336fcbfd8ac9802de46d5ac5e1657c903))
* **controls:** control panels in the MCP App, featured and in-use panels shown by default ([#507](https://github.com/yschimke/android-simulator/issues/507)) ([c8590fd](https://github.com/yschimke/android-simulator/commit/c8590fd5cb357a84d0f71aa803094bd9ae1017aa))
* **service:** quick filters on the app index ([#513](https://github.com/yschimke/android-simulator/issues/513)) ([d9e3f18](https://github.com/yschimke/android-simulator/commit/d9e3f18c93097a452001d5b39e963a423b281cb3))
* **simulator:** --user-ca installs the device's user CAs at launch ([#499](https://github.com/yschimke/android-simulator/issues/499)) ([0fd4e7e](https://github.com/yschimke/android-simulator/commit/0fd4e7e282c6a9e6e0949acee6925e4438661ba2))
* **simulator:** enforce the network security config's trust anchors and pins ([#496](https://github.com/yschimke/android-simulator/issues/496)) ([df0c608](https://github.com/yschimke/android-simulator/commit/df0c6080cd159a6d3272e2402335a9ed63dec18a))
* **simulator:** Google Fonts from a cache filled on demand ([#512](https://github.com/yschimke/android-simulator/issues/512)) ([eaf479e](https://github.com/yschimke/android-simulator/commit/eaf479ed71c5f7c77554e0493c5b43efa2561583))
* **simulator:** report the run's errors in one list ([#508](https://github.com/yschimke/android-simulator/issues/508)) ([44eefd1](https://github.com/yschimke/android-simulator/commit/44eefd1d43d96a36f471795e7a4c49eec1c02520))
* **simulator:** run Flutter debug APKs in a simulator service ([#511](https://github.com/yschimke/android-simulator/issues/511)) ([f0504d7](https://github.com/yschimke/android-simulator/commit/f0504d77e0cba8e1fae9f78a1f5a7c86c0173c7c))


### Bug Fixes

* **bionic:** don't run an APK library's destructors at the JVM's exit ([#505](https://github.com/yschimke/android-simulator/issues/505)) ([509078b](https://github.com/yschimke/android-simulator/commit/509078b19795320c3a632c5f802b2da1248b8f3a))
* **bionic:** keep the JVM's fault handler ahead of an app's ([#504](https://github.com/yschimke/android-simulator/issues/504)) ([a48f6f7](https://github.com/yschimke/android-simulator/commit/a48f6f73c165ea78a570b12cd66d6fe5825ccefa))
* **bionic:** run a Unity store game (Alto's Odyssey) in the simulator ([#500](https://github.com/yschimke/android-simulator/issues/500)) ([adf7a2e](https://github.com/yschimke/android-simulator/commit/adf7a2e23a567846d316857eb7484d779887cd4c))
* **simulator:** let an app's SSLServerSocket accept under the network gate ([#502](https://github.com/yschimke/android-simulator/issues/502)) ([1262a16](https://github.com/yschimke/android-simulator/commit/1262a1667daddfa8a946e7ccfe5972319c745418))
* **simulator:** list the errors command for MCP and harden apk triage ([#510](https://github.com/yschimke/android-simulator/issues/510)) ([991794b](https://github.com/yschimke/android-simulator/commit/991794b5fdcdf171606b14b087898f494351f9c5))

## [0.42.0](https://github.com/yschimke/android-simulator/compare/v0.41.0...v0.42.0) (2026-12-10)


### Features

* **scenario:** golden screenshot assertions with frame.matchesGolden ([#483](https://github.com/yschimke/android-simulator/issues/483)) ([1d7430e](https://github.com/yschimke/android-simulator/commit/1d7430eb54a3705a8d28683bc837af387bde9825))
* **simulator:** a location route drives a Health Services exercise's distance, speed and climb ([#489](https://github.com/yschimke/android-simulator/issues/489)) ([f09671d](https://github.com/yschimke/android-simulator/commit/f09671d308eb96d9ab3688a0feed2b3c4e2ffde1))
* **simulator:** apply the app's network security config to its cleartext traffic ([#493](https://github.com/yschimke/android-simulator/issues/493)) ([e84daa9](https://github.com/yschimke/android-simulator/commit/e84daa94a9ca076dcee41fe70a79596ce56ddb26))
* **simulator:** debugger attach, database inspector and named snapshots ([#486](https://github.com/yschimke/android-simulator/issues/486)) ([c3737b0](https://github.com/yschimke/android-simulator/commit/c3737b0293bd0ff3b4b4fb37e876970fa26e6443))
* **simulator:** display cutouts from the emulator overlays, with an under-cutout finding ([#487](https://github.com/yschimke/android-simulator/issues/487)) ([1423151](https://github.com/yschimke/android-simulator/commit/14231513b55c5a094b97bfd48f218ce9616378ba))
* **simulator:** don't keep activities, show taps and pointer location ([#485](https://github.com/yschimke/android-simulator/issues/485)) ([e0d77cf](https://github.com/yschimke/android-simulator/commit/e0d77cf4be530df78b0f840f712c819a662c9a31))
* **simulator:** draw native OpenGL ES on the bionic route, toward Unity on Linux ([#477](https://github.com/yschimke/android-simulator/issues/477)) ([01d7eff](https://github.com/yschimke/android-simulator/commit/01d7effef20471d209427512a2df4d7899514ef9))
* **simulator:** play location routes from GPX, KML, GeoJSON and presets ([#484](https://github.com/yschimke/android-simulator/issues/484)) ([c2babf8](https://github.com/yschimke/android-simulator/commit/c2babf8f0da65b8194a77363647025c74cd3ff86))
* **simulator:** run Flutter debug APKs on Flutter's Linux embedder engine ([#478](https://github.com/yschimke/android-simulator/issues/478)) ([9bb1643](https://github.com/yschimke/android-simulator/commit/9bb164347730bc44d5665aefd2e87961baf4dc79))
* **simulator:** screenrecord, as adb shell screenrecord records the screen ([#490](https://github.com/yschimke/android-simulator/issues/490)) ([94c1a4b](https://github.com/yschimke/android-simulator/commit/94c1a4b5f1f22e51d6b7a859d70733f620c4cde3))
* **simulator:** screenshot vision filters for colour-vision deficiencies and blur ([#492](https://github.com/yschimke/android-simulator/issues/492)) ([39a02f9](https://github.com/yschimke/android-simulator/commit/39a02f972a96e77911936799591cd957d57c7cf0))


### Bug Fixes

* **simulator:** Flutter shim UTF-8 strings and stale extracted assets ([#482](https://github.com/yschimke/android-simulator/issues/482)) ([3c8fb82](https://github.com/yschimke/android-simulator/commit/3c8fb821960fa841eb46ebe08e0e997028953064))
* **simulator:** judge a dialog by the cutout it reaches, not its activity's ([#495](https://github.com/yschimke/android-simulator/issues/495)) ([ef5afc3](https://github.com/yschimke/android-simulator/commit/ef5afc3335648729488a481de5253d5347e5542b))
* **simulator:** keep the launcher's home grid clear of a display cutout ([#488](https://github.com/yschimke/android-simulator/issues/488)) ([8ac6219](https://github.com/yschimke/android-simulator/commit/8ac621919ede586c50fde7bfe14be1ac0ce8238b))
* **web-preview:** stop the 3D turntable showing as changed on every PR ([#476](https://github.com/yschimke/android-simulator/issues/476)) ([52fbda0](https://github.com/yschimke/android-simulator/commit/52fbda02fffcde1cf7b8cc14c0f781a65f3cd799))

## [0.41.0](https://github.com/yschimke/android-simulator/compare/v0.40.0...v0.41.0) (2026-12-10)


### Features

* send an app's traffic to your own proxy, trusting its CA ([#474](https://github.com/yschimke/android-simulator/issues/474)) ([582a8c8](https://github.com/yschimke/android-simulator/commit/582a8c8c2af9aa9a1654ad8e31a198a013ca5342))
* **simulator:** remember the viewer's render mode in a cookie ([#475](https://github.com/yschimke/android-simulator/issues/475)) ([110ae94](https://github.com/yschimke/android-simulator/commit/110ae940db7e5753e86b164ff2e1220e3eb214be))


### Bug Fixes

* **service:** report session times by the sessions' clock ([#471](https://github.com/yschimke/android-simulator/issues/471)) ([57d2175](https://github.com/yschimke/android-simulator/commit/57d21753aac6326a69f004ece81ad3784c5e41e5))
* **simulator:** draw frames while a render-thread animation runs ([#473](https://github.com/yschimke/android-simulator/issues/473)) ([8654e4e](https://github.com/yschimke/android-simulator/commit/8654e4eade64fae4d68d70a8951b9c16c3205e93))

## [0.40.0](https://github.com/yschimke/android-simulator/compare/v0.39.0...v0.40.0) (2026-12-09)


### Features

* **mcp:** launch cards are snapshots; the side pane is the live view ([#469](https://github.com/yschimke/android-simulator/issues/469)) ([528286e](https://github.com/yschimke/android-simulator/commit/528286ed105b10282de1f1aad7b755f6c5dfb92c))
* **service:** play ?render=rc as an RC stream of changesets ([#463](https://github.com/yschimke/android-simulator/issues/463)) ([ec69a31](https://github.com/yschimke/android-simulator/commit/ec69a312983465ab527d93793e4a0ad72bf443c0))
* **service:** record viewer sessions to .rcrec and replay them with --scenario ([#464](https://github.com/yschimke/android-simulator/issues/464)) ([d711d01](https://github.com/yschimke/android-simulator/commit/d711d01931719e80e2bec496a101e706e453c321))
* **service:** stop sending pictures to RC pages, and link to the Wasm player ([#467](https://github.com/yschimke/android-simulator/issues/467)) ([921af18](https://github.com/yschimke/android-simulator/commit/921af1891dea31d49e048e067fa5bffcdb70d857))
* **viewer:** play ?render=cmp with rc-players' CMP Wasm player, and benchmark the frontends ([#462](https://github.com/yschimke/android-simulator/issues/462)) ([8aeb97a](https://github.com/yschimke/android-simulator/commit/8aeb97a9023930e30bb5930f5000be40d3faea62))


### Bug Fixes

* **desktop:** apply Linux fractional UI scale so menus and text are readable ([#468](https://github.com/yschimke/android-simulator/issues/468)) ([79e98a6](https://github.com/yschimke/android-simulator/commit/79e98a69e9d8a355fe5856ea49613e4b4e998cd2))
* **mcp:** build and install the project on an adb device instead of refusing it ([#465](https://github.com/yschimke/android-simulator/issues/465)) ([7980501](https://github.com/yschimke/android-simulator/commit/79805012e3fb15d2f7bb5e758d8540770da2d0a4))
* **mcp:** paused simulator views capture nothing and unpause when the session ends ([#466](https://github.com/yschimke/android-simulator/issues/466)) ([06287d3](https://github.com/yschimke/android-simulator/commit/06287d339e2f139434f7f4c0314adff11eec9386))
* **simulator:** accept Android's stand-alone day-of-week pattern in SimpleDateFormat ([#460](https://github.com/yschimke/android-simulator/issues/460)) ([66536a2](https://github.com/yschimke/android-simulator/commit/66536a22c74c61aab2193e2e4003e638188cbb19))
* **simulator:** resolve java.home in StoreCommand and live-update Preferences DataStore ([#458](https://github.com/yschimke/android-simulator/issues/458)) ([450367f](https://github.com/yschimke/android-simulator/commit/450367f633eaf399310d06ce76b13a2e32d5ea77))

## [0.39.0](https://github.com/yschimke/android-simulator/compare/v0.38.0...v0.39.0) (2026-12-08)


### Features

* **cli:** ship the layout and recomposition extractors from compose-preview-daemon 3.30.4 ([#454](https://github.com/yschimke/android-simulator/issues/454)) ([a832cf8](https://github.com/yschimke/android-simulator/commit/a832cf80de4f6f2315e4889c60354cec3c290190))
* **host-natives:** libmatrix_sdk_ffi and libsqlcipher host builds, so Element X starts ([#442](https://github.com/yschimke/android-simulator/issues/442)) ([a0562fc](https://github.com/yschimke/android-simulator/commit/a0562fce1b1f3aa068fdef99d7adf74a7e4538a9))
* **launch:** pool watch faces and the default process of multi-process apps ([#456](https://github.com/yschimke/android-simulator/issues/456)) ([881b388](https://github.com/yschimke/android-simulator/commit/881b388a439e51398869c966f6ce30e85cbb0997))
* **service:** launch phase timing and progress; index device badges ([#446](https://github.com/yschimke/android-simulator/issues/446)) ([a115416](https://github.com/yschimke/android-simulator/commit/a115416ad2e034233ecf0b62740ce0fa9d59a44c))
* **simulator:** Compose tree in Inspect, with recomposition counts; fix the highlight's offset ([#447](https://github.com/yschimke/android-simulator/issues/447)) ([5636c20](https://github.com/yschimke/android-simulator/commit/5636c2046b01d30d0a7fa8fbb2f1085d12012f23))
* **simulator:** pooled simulator JVMs that boot before their app is named ([#451](https://github.com/yschimke/android-simulator/issues/451)) ([8d99c80](https://github.com/yschimke/android-simulator/commit/8d99c80b57e1736c6e2ed622af18285e4bdc03aa))
* **simulator:** record compose/recomposition, and Inspect's Recompose heat map ([#452](https://github.com/yschimke/android-simulator/issues/452)) ([5689cc2](https://github.com/yschimke/android-simulator/commit/5689cc22b20659d2e9bc659cd0748a573394dfd0))
* **simulator:** run compose-preview-daemon's data extractors on screen ([#450](https://github.com/yschimke/android-simulator/issues/450)) ([7ff4a2c](https://github.com/yschimke/android-simulator/commit/7ff4a2cffeaa04e5dd738a127d3e92fea7b1ad58))
* **simulator:** simulate a phone without a Wear OS companion app ([#455](https://github.com/yschimke/android-simulator/issues/455)) ([fe0d177](https://github.com/yschimke/android-simulator/commit/fe0d1772afce7b040012188ae3b359ce11db6b7a))
* **simulator:** the service keeps a phone and a watch simulator JVM prepared ([#453](https://github.com/yschimke/android-simulator/issues/453)) ([4b8d92f](https://github.com/yschimke/android-simulator/commit/4b8d92f500b98bb8ad80426d74e29a75337d0468))
* **simulator:** Theme in Inspect, the Material theme and fonts on screen ([#448](https://github.com/yschimke/android-simulator/issues/448)) ([165b3d2](https://github.com/yschimke/android-simulator/commit/165b3d2cfd225a4bbdf0f5a6aa25026d32b62cf0))
* **viewer:** the tools panel starts closed, opened from the status bar ([#457](https://github.com/yschimke/android-simulator/issues/457)) ([cdee5d6](https://github.com/yschimke/android-simulator/commit/cdee5d62d9128cd74a96aeb25c483a07a2bb8430))


### Performance Improvements

* **simulator:** launch ~2 s faster: no headless Swing listener, C1-only JVM, variable fonts ([#449](https://github.com/yschimke/android-simulator/issues/449)) ([e51dd28](https://github.com/yschimke/android-simulator/commit/e51dd282e3305af7bac961b1becf09ed27b22fc5))

## [0.38.0](https://github.com/yschimke/android-simulator/compare/v0.37.0...v0.38.0) (2026-12-07)


### Features

* **simulator:** lay out the TV remote and car panels like real controllers ([#440](https://github.com/yschimke/android-simulator/issues/440)) ([7ffb7f6](https://github.com/yschimke/android-simulator/commit/7ffb7f61d70de47f25f2b894a7b944357d61cecc))

## [0.37.0](https://github.com/yschimke/android-simulator/compare/v0.36.1...v0.37.0) (2026-12-07)


### Features

* **simulator:** car panel with a Touchscreen toggle for rotary-only cars ([#438](https://github.com/yschimke/android-simulator/issues/438)) ([70ebada](https://github.com/yschimke/android-simulator/commit/70ebadafcbfd57436d4d101e430e2a076a70fe56))
* **simulator:** TV remote control panel ([#439](https://github.com/yschimke/android-simulator/issues/439)) ([6a6e57a](https://github.com/yschimke/android-simulator/commit/6a6e57ada01dae7ae08daf0d946229711d6027b8))


### Bug Fixes

* **service:** accept code-free Watch Face Format faces ([#437](https://github.com/yschimke/android-simulator/issues/437)) ([49b0328](https://github.com/yschimke/android-simulator/commit/49b03284cfbade331c10e40077b92ea23bc3c0a0))
* **simulator:** start glasses windows out of touch mode ([#435](https://github.com/yschimke/android-simulator/issues/435)) ([96f6acd](https://github.com/yschimke/android-simulator/commit/96f6acd2c26d2b814e24646fdb7f581df7355ebc))

## [0.36.1](https://github.com/yschimke/android-simulator/compare/v0.36.0...v0.36.1) (2026-12-07)


### Bug Fixes

* **service:** list each release repository once for all its apps ([#433](https://github.com/yschimke/android-simulator/issues/433)) ([afafacd](https://github.com/yschimke/android-simulator/commit/afafacdf3bcbd4130f80df8a35d74d0e748577ba))
* **service:** load apps' native code in jailed simulators from a provisioned host-natives directory ([#434](https://github.com/yschimke/android-simulator/issues/434)) ([99282ce](https://github.com/yschimke/android-simulator/commit/99282ce000ea29baaa9642241d560deec5c680e8))
* stream APKs to disk in sim-web; PBES1 ciphers from Bouncy Castle ([#431](https://github.com/yschimke/android-simulator/issues/431)) ([8bde897](https://github.com/yschimke/android-simulator/commit/8bde897ff4c50ef27a23b3d2a0a82bd81fef40dc))

## [0.36.0](https://github.com/yschimke/android-simulator/compare/v0.35.0...v0.36.0) (2026-12-07)


### Features

* **service:** experimental Remote Compose player for display lists ([#426](https://github.com/yschimke/android-simulator/issues/426)) ([ea68c67](https://github.com/yschimke/android-simulator/commit/ea68c675d617b4ab45842e2c04491fce593a769c))
* **simulator:** realistic DNS for a paired watch on Bluetooth ([#429](https://github.com/yschimke/android-simulator/issues/429)) ([a8ff956](https://github.com/yschimke/android-simulator/commit/a8ff9568c96a72ee3f12807695ae30257efc111f))


### Bug Fixes

* **service:** keep a startup screen per display size, not one per device ([#421](https://github.com/yschimke/android-simulator/issues/421)) ([6dcbefa](https://github.com/yschimke/android-simulator/commit/6dcbefa91184ecd57f279200e0bb3545d776674e))
* **service:** show an embed the startup screen of the size it picks ([#422](https://github.com/yschimke/android-simulator/issues/422)) ([4e030e5](https://github.com/yschimke/android-simulator/commit/4e030e5abba1a4c2c40c1f242ec0ff2ebfc8e2e2))
* **simulator:** record vector drawables in display lists as their pixels ([#427](https://github.com/yschimke/android-simulator/issues/427)) ([2801f87](https://github.com/yschimke/android-simulator/commit/2801f8752496d36d01db4c43d969bc50925a9dc6))


### Performance Improvements

* **simulator:** draw gradients as display-list operations ([#425](https://github.com/yschimke/android-simulator/issues/425)) ([bf807a7](https://github.com/yschimke/android-simulator/commit/bf807a721ca37f583beb0efd5d35e199700019b1))
* **simulator:** send each display-list raster once, by id ([#424](https://github.com/yschimke/android-simulator/issues/424)) ([9b14e96](https://github.com/yschimke/android-simulator/commit/9b14e9627a11c78087c26fbb45b7fb13ad96420d))

## [0.35.0](https://github.com/yschimke/android-simulator/compare/v0.34.0...v0.35.0) (2026-12-06)


### Features

* **mcp:** expose an app's App Functions as MCP tools when enabled ([#404](https://github.com/yschimke/android-simulator/issues/404)) ([7203f51](https://github.com/yschimke/android-simulator/commit/7203f5188c216aa65683b14248116142d4b02942))
* **mcp:** make the simulator App screen-first, drawing what the agent does ([#418](https://github.com/yschimke/android-simulator/issues/418)) ([2014d2a](https://github.com/yschimke/android-simulator/commit/2014d2aceb5cbf6223ddc5b57e5138470a67965c))
* **mcp:** offer built and recent APKs to launch from the simulator App's idle screen ([#413](https://github.com/yschimke/android-simulator/issues/413)) ([f32d5e2](https://github.com/yschimke/android-simulator/commit/f32d5e2a6ddf017a04ccee8985c63d0cf70a9004))
* **simulator:** continue sessions between the web viewer and the desktop app ([#407](https://github.com/yschimke/android-simulator/issues/407)) ([7ba9b26](https://github.com/yschimke/android-simulator/commit/7ba9b26d54a619cc53a3129d7eeb6a8f73a0fa4b))
* **simulator:** draw Java OpenGL ES on the host's EGL ([#406](https://github.com/yschimke/android-simulator/issues/406)) ([fa00754](https://github.com/yschimke/android-simulator/commit/fa007542da48ea0454f13b837e7e728f3797adf0))
* **simulator:** reorganise the viewer and desktop UI around toolbars, menus and a side panel ([#403](https://github.com/yschimke/android-simulator/issues/403)) ([0f93aff](https://github.com/yschimke/android-simulator/commit/0f93affb046e6bb6c160a7e81b468acae5f32af3))
* **simulator:** run libGDX and Arc games and other GL apps: host natives, R8 constructors, app C beside host builds ([#410](https://github.com/yschimke/android-simulator/issues/410)) ([715381e](https://github.com/yschimke/android-simulator/commit/715381e7c548bb46296dffae40c21bd1a61f50c8))
* **simulator:** serve system services from a world process over the device bus ([#411](https://github.com/yschimke/android-simulator/issues/411)) ([0f44fe4](https://github.com/yschimke/android-simulator/commit/0f44fe4e262484ac1f21a4ed6db583aae67a4ac6))
* **simulator:** turn a phone's display for an activity locked to landscape or portrait ([#416](https://github.com/yschimke/android-simulator/issues/416)) ([06e9647](https://github.com/yschimke/android-simulator/commit/06e9647dbfbdab6426b420aa1c08753c4f92de5e))
* **web:** show AI glasses beside the phone, with their touchpad ([#417](https://github.com/yschimke/android-simulator/issues/417)) ([06656bd](https://github.com/yschimke/android-simulator/commit/06656bd7ba10142fb39a62c65b1dfd4f18feb044))


### Bug Fixes

* **ci:** deflake LNReader, the XR velocity test and build-logic's ktfmt resolve ([#412](https://github.com/yschimke/android-simulator/issues/412)) ([cc4d055](https://github.com/yschimke/android-simulator/commit/cc4d055b6547b7135065db1816e6ee35c73e3075))
* **mcp:** avoid disabling toolbar on Live polls and reset device/screen state on session switch or stop ([#402](https://github.com/yschimke/android-simulator/issues/402)) ([63bc655](https://github.com/yschimke/android-simulator/commit/63bc655d8c09f7c0623d51ba77a1133f6be1533e))
* **mcp:** keep other devices' App Function calls across a restart, and one null branch ([#408](https://github.com/yschimke/android-simulator/issues/408)) ([0f86d0f](https://github.com/yschimke/android-simulator/commit/0f86d0f27f5bac3b7a705163201a00f7507a91f9))
* **mcp:** queue the menu's Back and Home behind typing ([#419](https://github.com/yschimke/android-simulator/issues/419)) ([34a9103](https://github.com/yschimke/android-simulator/commit/34a9103886f28d616a6c018730eae48e463349c6))


### Performance Improvements

* **simulator:** answer reads without a UI settle and wait less for stillness ([#414](https://github.com/yschimke/android-simulator/issues/414)) ([045526f](https://github.com/yschimke/android-simulator/commit/045526fca90fa201380eaddf32f4d5f9f0acd6f4))
* **simulator:** convert dex in parallel and cache the system apps' bundles ([#415](https://github.com/yschimke/android-simulator/issues/415)) ([2ebe872](https://github.com/yschimke/android-simulator/commit/2ebe8723a587141c4c5dff5780ac9b85fbca7ecf))

## [0.34.0](https://github.com/yschimke/android-simulator/compare/v0.33.0...v0.34.0) (2026-12-06)


### Features

* **car:** add AAOS car_service, CarConnection, projected feature detection, and template support ([#394](https://github.com/yschimke/android-simulator/issues/394)) ([3bb5341](https://github.com/yschimke/android-simulator/commit/3bb5341b3b873c6212cb939bf275d0e66e599002))
* **simulator:** add gRPC audio streaming, mic injection, and host mic toggle ([#393](https://github.com/yschimke/android-simulator/issues/393)) ([a9447ff](https://github.com/yschimke/android-simulator/commit/a9447ff816750fc90e0ee23f80f85857b222adc5))
* **simulator:** add multi-touch pinch, key long-press, streaming sensors, and unary logcat ([#397](https://github.com/yschimke/android-simulator/issues/397)) ([9fad661](https://github.com/yschimke/android-simulator/commit/9fad661f99f6517e2e6930ebbc76b5ac1f5dc6eb))
* **simulator:** add telephony calls, XR controls, virtual cameras, environment, and snapshots ([#398](https://github.com/yschimke/android-simulator/issues/398)) ([f7578e2](https://github.com/yschimke/android-simulator/commit/f7578e23063a1cc813755f54a3e1015ce9d6fe6a))
* **simulator:** improve Android 13-17 (API 33-37) behavior fidelity ([#400](https://github.com/yschimke/android-simulator/issues/400)) ([2db01d1](https://github.com/yschimke/android-simulator/commit/2db01d1721744db575f64f585ad74a5e79f328ea))
* **simulator:** support adb forward and adb reverse port forwarding ([#395](https://github.com/yschimke/android-simulator/issues/395)) ([b052641](https://github.com/yschimke/android-simulator/commit/b052641dfb905edf61d8963e1badeed103cf99bb))


### Bug Fixes

* **simulator:** address gRPC audio pacing, stream ordering, logcat timestamps, and hinge updates ([#399](https://github.com/yschimke/android-simulator/issues/399)) ([689531f](https://github.com/yschimke/android-simulator/commit/689531f56e040e384ec1590e5f9beddcb8c72ca6))
* **simulator:** reserve identity display IDs and update existing console displays in place ([#392](https://github.com/yschimke/android-simulator/issues/392)) ([6a86ece](https://github.com/yschimke/android-simulator/commit/6a86ece513383e95d83d117afc6f4eedcc717c61))
* **simulator:** stop paced gRPC injectAudio delivery when RPC is cancelled ([#401](https://github.com/yschimke/android-simulator/issues/401)) ([c4ad815](https://github.com/yschimke/android-simulator/commit/c4ad8158c4c8fe68b9c0040284cd67c8a2a61363))

## [0.33.0](https://github.com/yschimke/android-simulator/compare/v0.32.0...v0.33.0) (2026-12-05)


### Features

* **desktop:** rewrite desktop shell windows in Compose Multiplatform ([#389](https://github.com/yschimke/android-simulator/issues/389)) ([94b933c](https://github.com/yschimke/android-simulator/commit/94b933c66215163fad276294fd17e7f274d9ce04))
* **simulator:** expand Android Studio gRPC, emulator console, and adb controls ([#388](https://github.com/yschimke/android-simulator/issues/388)) ([bb97e9a](https://github.com/yschimke/android-simulator/commit/bb97e9ac2fc91c5e171089a2f753eb0888e380ad))


### Bug Fixes

* **simulator:** filter virtual sensor dispatch and preserve secondary display IDs ([#390](https://github.com/yschimke/android-simulator/issues/390)) ([abfd7f9](https://github.com/yschimke/android-simulator/commit/abfd7f94627ca80835e31c19832f3ae12945b29d))
* **xr:** provide Geospatial runtime proxy and hide spatial panels in Home Space ([#391](https://github.com/yschimke/android-simulator/issues/391)) ([498056b](https://github.com/yschimke/android-simulator/commit/498056b9d1ff3744f5903236eeafbd788e43b084))

## [0.32.0](https://github.com/yschimke/android-simulator/compare/v0.31.0...v0.32.0) (2026-12-05)


### Features

* **desktop:** 3D device view rendered with Filament ([#378](https://github.com/yschimke/android-simulator/issues/378)) ([48a753e](https://github.com/yschimke/android-simulator/commit/48a753e8b73641dcffc80dbd0a4c92125399507e))
* **simulator:** add offline Geocoder and configurable default location ([#383](https://github.com/yschimke/android-simulator/issues/383)) ([f80031a](https://github.com/yschimke/android-simulator/commit/f80031af581a12f6cda7fb658f083eaf8683f657))
* **simulator:** add TV, Quest, and multi-device/service form-factor launches ([#380](https://github.com/yschimke/android-simulator/issues/380)) ([a90404d](https://github.com/yschimke/android-simulator/commit/a90404d44f4da133e198bbbadd5bd2ad775c9d69))
* **simulator:** camera from a video, a live feed, or the person's own camera ([#375](https://github.com/yschimke/android-simulator/issues/375)) ([a63fed6](https://github.com/yschimke/android-simulator/commit/a63fed682c9417d43d22e1fc3bfb89f427e82724))
* **simulator:** microphone from a file, a live feed, or the person's own microphone ([#376](https://github.com/yschimke/android-simulator/issues/376)) ([4dc206f](https://github.com/yschimke/android-simulator/commit/4dc206f0cfe23330f76f9516252a7ca8b0df2ad8))
* **simulator:** toasts to the agent, media players without POST_NOTIFICATIONS, WebView viewport and transparency ([#372](https://github.com/yschimke/android-simulator/issues/372)) ([9f69b18](https://github.com/yschimke/android-simulator/commit/9f69b18848fdd6e105f8fddebeccbdba19e10cb1))
* **store:** add Fastlane and AGPP screenshot integration with Play form-factor rules ([#373](https://github.com/yschimke/android-simulator/issues/373)) ([71208a9](https://github.com/yschimke/android-simulator/commit/71208a9bc713cc0fbbc3705058b9174679cf6c36))
* **xr:** add Full Space XR runtime and 3D panel compositor ([#384](https://github.com/yschimke/android-simulator/issues/384)) ([2fff05e](https://github.com/yschimke/android-simulator/commit/2fff05eb08bb149aaca12fe1dee164ef37e48cef))


### Bug Fixes

* **desktop:** foldable shows its frame only flat or shut; drop non-round Wear OS bodies ([#382](https://github.com/yschimke/android-simulator/issues/382)) ([15d87da](https://github.com/yschimke/android-simulator/commit/15d87da9dcf4f3d8ff92db2fa643abec3c589529))
* **simulator-service:** include TV, Glimmer, XR, Quest, and Car in viewer device plan ([#381](https://github.com/yschimke/android-simulator/issues/381)) ([e52bee4](https://github.com/yschimke/android-simulator/commit/e52bee46c0f6ef80ecc74a98ce2b1e0cbd7613b8))
* **simulator:** each recording device gets the viewer's microphone; MP4 tracks keep their start delay ([#377](https://github.com/yschimke/android-simulator/issues/377)) ([08b061f](https://github.com/yschimke/android-simulator/commit/08b061fa51d3a429611eafe72c70087cacb0ed5f))
* **simulator:** seed default location before providers and preserve gmsLocation baseline ([#385](https://github.com/yschimke/android-simulator/issues/385)) ([cf8913c](https://github.com/yschimke/android-simulator/commit/cf8913cb00f47c124f9d031588ff5054fcf54b07))
* **store:** run each store update target in a child JVM subprocess ([#379](https://github.com/yschimke/android-simulator/issues/379)) ([80473cf](https://github.com/yschimke/android-simulator/commit/80473cf4982f33f0bbdb745e520c32d427456e08))

## [0.31.0](https://github.com/yschimke/android-simulator/compare/v0.30.0...v0.31.0) (2026-12-05)


### Features

* **a11y:** simulated screen reader, keyboard focus traversal, and switch-access flows ([#365](https://github.com/yschimke/android-simulator/issues/365)) ([dee2398](https://github.com/yschimke/android-simulator/commit/dee2398bf8812037f04162834ae394716944d907))
* add runtime Protobuf schema introspection and DataStore auto-detection ([#367](https://github.com/yschimke/android-simulator/issues/367)) ([75f21fc](https://github.com/yschimke/android-simulator/commit/75f21fc99054a665082986665750d978dbb1d86a))
* add SharedPreferences and DataStore (Preferences + Proto) inspector ([#358](https://github.com/yschimke/android-simulator/issues/358)) ([b0530df](https://github.com/yschimke/android-simulator/commit/b0530df002445a8dde46ed14846a990de7b914f1))
* **network:** HAR replay and per-route fault injection ([#361](https://github.com/yschimke/android-simulator/issues/361)) ([4e28ed8](https://github.com/yschimke/android-simulator/commit/4e28ed87b2e4d2091b1c2d490744c711aa77aed1))
* **privacy:** canary data, egress scan, per-SDK attribution and Data Safety audit ([#364](https://github.com/yschimke/android-simulator/issues/364)) ([a4a150c](https://github.com/yschimke/android-simulator/commit/a4a150c6a0ae29abb3cdaf71d999fbc8f53da415))
* **scenario:** record sessions, match crashes and export androidTests ([#363](https://github.com/yschimke/android-simulator/issues/363)) ([c48266f](https://github.com/yschimke/android-simulator/commit/c48266ff314f41e370a625bbee952da650a51eb3))
* **simulator:** device-wide clock control, fast-forward stepping, Doze and App Standby ([#366](https://github.com/yschimke/android-simulator/issues/366)) ([e590f9e](https://github.com/yschimke/android-simulator/commit/e590f9e8406ac23b80c2b681106b731b595700ad))
* **simulator:** EGL10, GLSurfaceView and GLES20 setup without a GPU ([#360](https://github.com/yschimke/android-simulator/issues/360)) ([1a8c75b](https://github.com/yschimke/android-simulator/commit/1a8c75b552da80231ffa6c9c1bd96973a6735b9d))
* **simulator:** inspect Jetpack Navigation graphs, fragments and screen coverage ([#371](https://github.com/yschimke/android-simulator/issues/371)) ([23ae943](https://github.com/yschimke/android-simulator/commit/23ae943aa2ea0d72b8612548a872c4b0e239330c))
* **simulator:** on-the-fly pseudolocales, localization QA, and store screenshots ([#362](https://github.com/yschimke/android-simulator/issues/362)) ([80e8dec](https://github.com/yschimke/android-simulator/commit/80e8decc37b411120ec5dad00ef2299c9016a035))
* **simulator:** phone cameras for Camera2, CameraX and the old Camera API ([#357](https://github.com/yschimke/android-simulator/issues/357)) ([449ef53](https://github.com/yschimke/android-simulator/commit/449ef53493dfc13a7c744f0316cd9b25d8266d9c))


### Bug Fixes

* **check:** make localization check opt-in so unconfigured check runs pass ([#368](https://github.com/yschimke/android-simulator/issues/368)) ([abe8e6a](https://github.com/yschimke/android-simulator/commit/abe8e6a030433503b739f3eecd64938c95ac3fe6))
* **simulator:** whole emoji in SMS parts, root inserts, MMS in conversations, repeating bursts ([#370](https://github.com/yschimke/android-simulator/issues/370)) ([a831a60](https://github.com/yschimke/android-simulator/commit/a831a603213f69934528bff7dfa1251f942f6f50))

## [0.30.0](https://github.com/yschimke/android-simulator/compare/v0.29.0...v0.30.0) (2026-12-05)


### Features

* **cast:** virtual receivers as MediaRouter routes, idle reasons, and remote MediaExtractor sources ([#339](https://github.com/yschimke/android-simulator/issues/339)) ([c8abca1](https://github.com/yschimke/android-simulator/commit/c8abca19ec2cee3a4a035919030d08f196af50df))
* **findings:** opt-in runtime findings that point at Android skills ([#344](https://github.com/yschimke/android-simulator/issues/344)) ([b45bc96](https://github.com/yschimke/android-simulator/commit/b45bc96584b403f548833d8f206be16457c8b657))
* **media:** MediaExtractor reads Matroska and WebM ([#342](https://github.com/yschimke/android-simulator/issues/342)) ([ea9d44c](https://github.com/yschimke/android-simulator/commit/ea9d44c38f605da3906d99bf4834d219d34ce5cc))
* **simulator:** telephony SMS, APK-first platform libraries and libcore stand-ins ([#356](https://github.com/yschimke/android-simulator/issues/356)) ([133c93a](https://github.com/yschimke/android-simulator/commit/133c93a4696534ce48e1635d31bb42a235928ded))


### Bug Fixes

* **simulator:** run 20 F-Droid apps' unique features ([#345](https://github.com/yschimke/android-simulator/issues/345)) ([5b432dd](https://github.com/yschimke/android-simulator/commit/5b432ddffd6b3c9733a28fa1eed91b1c07d6e2a5))

## [0.29.0](https://github.com/yschimke/android-simulator/compare/v0.28.0...v0.29.0) (2026-12-04)


### Features

* **viewer:** operator Logcat panel, and the add-panel menu grouped by device ([#335](https://github.com/yschimke/android-simulator/issues/335)) ([017f6ef](https://github.com/yschimke/android-simulator/commit/017f6efa5cada091f847929424f3f4030e3764e7))


### Bug Fixes

* **web:** keep a finger fling's speed from the browser to the simulator ([#336](https://github.com/yschimke/android-simulator/issues/336)) ([e111258](https://github.com/yschimke/android-simulator/commit/e11125831d2cbb65d3ac966edcfb5b12046f8448))

## [0.28.0](https://github.com/yschimke/android-simulator/compare/v0.27.0...v0.28.0) (2026-12-04)


### Features

* **service:** version footer, /status page and PR builds in the version menu ([#330](https://github.com/yschimke/android-simulator/issues/330)) ([6c66d9c](https://github.com/yschimke/android-simulator/commit/6c66d9c74bb62f7a9949d93a22657994040d3fa3))


### Bug Fixes

* **deps:** update rc-players to 4.5.2 ([#334](https://github.com/yschimke/android-simulator/issues/334)) ([e72672d](https://github.com/yschimke/android-simulator/commit/e72672daa7fb080263101f5e249c8006975860e9))
* **host-natives:** link libgcc_s into the bionic libc stand-in for _Unwind_Resume ([#329](https://github.com/yschimke/android-simulator/issues/329)) ([457a3e7](https://github.com/yschimke/android-simulator/commit/457a3e76322d3865990bde1f1e3271c13ddc0c57))
* **simulator:** initialize a merged library's names together, ending the LNReader initHybrid race ([#331](https://github.com/yschimke/android-simulator/issues/331)) ([c680789](https://github.com/yschimke/android-simulator/commit/c680789a21e544a429e8285495ffb9d2e39580eb))
* **simulator:** leave a running initializer out of the merged-name sweep ([#333](https://github.com/yschimke/android-simulator/issues/333)) ([6687fe2](https://github.com/yschimke/android-simulator/commit/6687fe26e60580cdd2c291a79835b8f668348042))

## [0.27.0](https://github.com/yschimke/android-simulator/compare/v0.26.0...v0.27.0) (2026-12-04)


### Features

* show AI glasses' display in the CLI, desktop, remote and service windows ([#325](https://github.com/yschimke/android-simulator/issues/325)) ([ea7791d](https://github.com/yschimke/android-simulator/commit/ea7791db1a119a421947406525f07d960fa5d23c))


### Bug Fixes

* **simulator:** close the glasses' window on the simulator thread ([#328](https://github.com/yschimke/android-simulator/issues/328)) ([536a890](https://github.com/yschimke/android-simulator/commit/536a890e6159b140fcc2bb29ba5d4f47b5adaeb1))
* **simulator:** start the first-declared launcher activity, and keep system UI out of the app's StrictMode ([#323](https://github.com/yschimke/android-simulator/issues/323)) ([5a38f4e](https://github.com/yschimke/android-simulator/commit/5a38f4ee8cd5315fbb3336b75a3bef11d2abaaf0))

## [0.26.0](https://github.com/yschimke/android-simulator/compare/v0.25.0...v0.26.0) (2026-12-04)


### Features

* glasses plugin, Projected service and Glimmer samples ([#304](https://github.com/yschimke/android-simulator/issues/304)) ([6b26ffd](https://github.com/yschimke/android-simulator/commit/6b26ffdf01d0927238ab8812c4a1169d3e2bfbaa))
* **gms-auth:** an account picker for legacy Google Sign-In, with several accounts ([#297](https://github.com/yschimke/android-simulator/issues/297)) ([80d7d18](https://github.com/yschimke/android-simulator/commit/80d7d183106be9f621740b9d9ab6098ba7cf06e1))
* **mcp:** name every control-channel command in simulator_command and accept plugins' own ([#314](https://github.com/yschimke/android-simulator/issues/314)) ([a9e80de](https://github.com/yschimke/android-simulator/commit/a9e80de9acb4fd956597062e15e8e92d74052669))
* **service:** flow the index's repositories as cards so one-app repositories share a line ([#298](https://github.com/yschimke/android-simulator/issues/298)) ([cf7beeb](https://github.com/yschimke/android-simulator/commit/cf7beeb208974412bf52722543ad4f0a50fcfe48))
* **service:** let a session fold, unfold and resize its phone, and keep folds consistent ([#303](https://github.com/yschimke/android-simulator/issues/303)) ([d7e5205](https://github.com/yschimke/android-simulator/commit/d7e5205838e5842e215dfca9086cbf7755516f20))
* **service:** open a PR build at the screen its description names ([#300](https://github.com/yschimke/android-simulator/issues/300)) ([d078b9d](https://github.com/yschimke/android-simulator/commit/d078b9d4b9e80828f53415180d4e367d3f64d18a))
* **service:** show the control panels in use, and add the others from a menu ([#306](https://github.com/yschimke/android-simulator/issues/306)) ([38861a9](https://github.com/yschimke/android-simulator/commit/38861a9498f8d6cca856ecd0d4a048d9ebe34af9))
* **service:** start each device from the page, with its own display and Android version ([#294](https://github.com/yschimke/android-simulator/issues/294)) ([8341619](https://github.com/yschimke/android-simulator/commit/8341619e6da2b003f6a23cb11ace1873dd856a64))
* **simulator:** closer-to-Pixel system UI and launcher widgets, with system UI previews ([#308](https://github.com/yschimke/android-simulator/issues/308)) ([3294e70](https://github.com/yschimke/android-simulator/commit/3294e70dd57182e7da98f7f578ce38d72f684ae1))
* **simulator:** load an APK's own libraries at startup and unpack packed relocations ([#290](https://github.com/yschimke/android-simulator/issues/290)) ([d7ea0c8](https://github.com/yschimke/android-simulator/commit/d7ea0c8578f51aa6a572f80e03d9ebc3168d901b))
* **simulator:** Wear OS 6/7 system UI, Wear previews, and system UI on by default in the service ([#322](https://github.com/yschimke/android-simulator/issues/322)) ([77bd349](https://github.com/yschimke/android-simulator/commit/77bd3491d2024e92aa553fac12eb663756350537))
* **system-apps:** preview the Clock and Settings screens ([#301](https://github.com/yschimke/android-simulator/issues/301)) ([0dc816e](https://github.com/yschimke/android-simulator/commit/0dc816ef4627b9fe21dee4e4b166cc307be1b581))
* **wear:** add a watch app's widgets and complications by default, with watch face and widgets panels ([#302](https://github.com/yschimke/android-simulator/issues/302)) ([242e86e](https://github.com/yschimke/android-simulator/commit/242e86ed88b0a1174d8f5569777b3a03175dfac6))
* **wear:** curve the carousel's page indicator, and lay widgets out as tiles ([#316](https://github.com/yschimke/android-simulator/issues/316)) ([55ee3da](https://github.com/yschimke/android-simulator/commit/55ee3da56874a743b058602d0e9c852fdf9e148e))


### Bug Fixes

* **bionic:** give getaddrinfo's results bionic's struct addrinfo layout ([#324](https://github.com/yschimke/android-simulator/issues/324)) ([9997eb2](https://github.com/yschimke/android-simulator/commit/9997eb2e8ef0a2990e6eb60082d2fa2086d27338))
* get main's CI green (system UI sample lint, and its capture's cache) ([#318](https://github.com/yschimke/android-simulator/issues/318)) ([f0e260f](https://github.com/yschimke/android-simulator/commit/f0e260f261db377b0c86dda2734c80b6cd9c5325))
* **host-natives:** run Mattermost and Joplin's own libraries on the bionic route ([#299](https://github.com/yschimke/android-simulator/issues/299)) ([8fd8125](https://github.com/yschimke/android-simulator/commit/8fd81258bebbec89b5728e567f24ed4cc8add392))
* **host-natives:** run no static destructors of an APK's own libraries at exit ([#293](https://github.com/yschimke/android-simulator/issues/293)) ([cf9fc08](https://github.com/yschimke/android-simulator/commit/cf9fc08ceae8e7c216b66fe0ae70c52e14a1c240))
* **host-natives:** stand in for libstdc++.so and libEGL.so on the bionic route ([#315](https://github.com/yschimke/android-simulator/issues/315)) ([d163f44](https://github.com/yschimke/android-simulator/commit/d163f44b4090d15c53d3b4d2cabb866f7d2cf716))
* **mcp:** let simulator_command's shared arguments carry the new commands' values ([#317](https://github.com/yschimke/android-simulator/issues/317)) ([eb32ad6](https://github.com/yschimke/android-simulator/commit/eb32ad6ee160bfb6d24523a79436113387c8267b))
* **service:** lay control panel documents out at the panel's size and density ([#310](https://github.com/yschimke/android-simulator/issues/310)) ([da06dc6](https://github.com/yschimke/android-simulator/commit/da06dc6e681cebbe0bae26d74d5b3544eaf16796))
* **service:** send a starting device's progress without rebuilding the running screens ([#295](https://github.com/yschimke/android-simulator/issues/295)) ([219da07](https://github.com/yschimke/android-simulator/commit/219da07d52d1f21d679f41a0a6f780643719d44b))
* **simulator-service:** keep the viewer script under the class file's 64 KB string limit ([#307](https://github.com/yschimke/android-simulator/issues/307)) ([04b9dbb](https://github.com/yschimke/android-simulator/commit/04b9dbbd371af5d9a6e098b4fa41ab254cf765c4))
* **simulator:** connect a bind made before the session once it starts ([#292](https://github.com/yschimke/android-simulator/issues/292)) ([da315ed](https://github.com/yschimke/android-simulator/commit/da315ed0d54e3bdcb1f7f878e8fb0f93f9973fd2))
* **simulator:** log android.os.Trace misuse instead of throwing, as a device does ([#311](https://github.com/yschimke/android-simulator/issues/311)) ([dfac58e](https://github.com/yschimke/android-simulator/commit/dfac58e806478edea5946f1b378581da21b30366))
* **simulator:** run Joplin, Standard Notes and Status, and test five RN apps nightly ([#309](https://github.com/yschimke/android-simulator/issues/309)) ([12d6422](https://github.com/yschimke/android-simulator/commit/12d64220352e673c8c7452d5157d0f34b6ecf501))

## [0.25.0](https://github.com/yschimke/android-simulator/compare/v0.24.0...v0.25.0) (2026-12-03)


### Features

* **service:** convert a new PR build first and post its link once it boots at once ([#289](https://github.com/yschimke/android-simulator/issues/289)) ([3346af4](https://github.com/yschimke/android-simulator/commit/3346af4f326c17447287f9dd4727e324a1f84672))
* **simulator:** run an APK's own x86_64 native libraries on glibc ([#286](https://github.com/yschimke/android-simulator/issues/286)) ([6622518](https://github.com/yschimke/android-simulator/commit/6622518e8ec0097ee28510168a6e513014b078ba))
* **simulator:** run React Native APKs on their own x86_64 libraries by default on Linux ([#287](https://github.com/yschimke/android-simulator/issues/287)) ([ddfc8d9](https://github.com/yschimke/android-simulator/commit/ddfc8d93a146f4dc42e04efe4e611ff311a362c2))


### Bug Fixes

* **host-natives:** build a React Native app's native configuration without its JS bundle ([#285](https://github.com/yschimke/android-simulator/issues/285)) ([28ed57b](https://github.com/yschimke/android-simulator/commit/28ed57bca3597bdd66b689d630843210f11fbd81))
* **service:** show startup screens whole and larger on the index page ([#288](https://github.com/yschimke/android-simulator/issues/288)) ([99a971d](https://github.com/yschimke/android-simulator/commit/99a971dfe95edeed5b2adaf70d749cc931890513))

## [0.24.0](https://github.com/yschimke/android-simulator/compare/v0.23.0...v0.24.0) (2026-12-03)


### Features

* **service:** fill in missing startup screenshots from an idle host ([#281](https://github.com/yschimke/android-simulator/issues/281)) ([5309d8e](https://github.com/yschimke/android-simulator/commit/5309d8eaa7df8d78625c0e9884af9513866d2b6a))
* **simulator:** run React Native apps through host builds (spike), and name framework blockers ([#279](https://github.com/yschimke/android-simulator/issues/279)) ([ed1e6af](https://github.com/yschimke/android-simulator/commit/ed1e6af2bc19af1b3623e6d9d2a1ad852e8a8dc2))


### Bug Fixes

* **simulator:** free a release APK's Guava from inert shadows, and keep crash headlines in diagnostics ([#282](https://github.com/yschimke/android-simulator/issues/282)) ([c75ca0c](https://github.com/yschimke/android-simulator/commit/c75ca0cf65f11148eda075a5a05e77fcbf8b05d9))

## [0.23.0](https://github.com/yschimke/android-simulator/compare/v0.22.0...v0.23.0) (2026-12-03)


### Features

* **remote:** run and drive apps on a deployed simulator service ([#277](https://github.com/yschimke/android-simulator/issues/277)) ([3b85df4](https://github.com/yschimke/android-simulator/commit/3b85df4520eec72043c1a8cf84bf3ea72c67352f))


### Bug Fixes

* **remote:** wake hibernated REST sessions and keep viewer input in order ([#278](https://github.com/yschimke/android-simulator/issues/278)) ([f0e884b](https://github.com/yschimke/android-simulator/commit/f0e884b29178c90fbe11c50b3f3af241892c4c5e))
* **sim-publish:** don't let a superseded run overwrite a newer run's sticky status ([#275](https://github.com/yschimke/android-simulator/issues/275)) ([94a4a52](https://github.com/yschimke/android-simulator/commit/94a4a524bdd11500bdd6611d0423b79d080b8f8c))

## [0.22.0](https://github.com/yschimke/android-simulator/compare/v0.21.0...v0.22.0) (2026-12-03)


### Features

* **service:** say how a simulator died, and let an app ask for more memory ([#269](https://github.com/yschimke/android-simulator/issues/269)) ([ec389dc](https://github.com/yschimke/android-simulator/commit/ec389dc7ed9fb5018d557fb3e04c86d45eb3291f))
* **simulator:** polish the control panels' layout and controls ([#270](https://github.com/yschimke/android-simulator/issues/270)) ([51ac594](https://github.com/yschimke/android-simulator/commit/51ac594fa31c1679af3c73879ba8dd5c43a7e6ac))
* **simulator:** show the Android 12 splash screen on app launches ([#271](https://github.com/yschimke/android-simulator/issues/271)) ([a3207a2](https://github.com/yschimke/android-simulator/commit/a3207a22f35fa56ea7cecb86de7471cc2cdddff6))


### Bug Fixes

* **chromium:** give a cold first start 90 s to open DevTools ([#268](https://github.com/yschimke/android-simulator/issues/268)) ([9bc9a69](https://github.com/yschimke/android-simulator/commit/9bc9a69f5aaeffe2ecb99917e20b470421fa5c97))
* **simulator:** keep a splash screen on its own display ([#273](https://github.com/yschimke/android-simulator/issues/273)) ([0e253e4](https://github.com/yschimke/android-simulator/commit/0e253e4e335e6f07b848db5ac1074e97ffe779ad))

## [0.21.0](https://github.com/yschimke/android-simulator/compare/v0.20.0...v0.21.0) (2026-12-03)


### Features

* **service:** guest sign-in with smaller limits and an operator off switch ([#266](https://github.com/yschimke/android-simulator/issues/266)) ([47ed5da](https://github.com/yschimke/android-simulator/commit/47ed5daa0e4bcd18c0addb59e7a364a9286d5493))
* **service:** index with startup screens, collapsible repos and app favourites ([#258](https://github.com/yschimke/android-simulator/issues/258)) ([b7e5410](https://github.com/yschimke/android-simulator/commit/b7e54102ba3626d64b39249d9f989a7ed5211a48))
* **simulator:** capture a plugin's own panel document at build time ([#263](https://github.com/yschimke/android-simulator/issues/263)) ([4922e31](https://github.com/yschimke/android-simulator/commit/4922e314bb49dac35e02cfb135c1e3d2e49868b1))
* **simulator:** logcat viewer in the web and desktop simulator apps ([#260](https://github.com/yschimke/android-simulator/issues/260)) ([95c1ef3](https://github.com/yschimke/android-simulator/commit/95c1ef3b11504bb1ef78593ccef5454c342df44b))
* **simulator:** prototype control panels as whole Remote Compose documents ([#259](https://github.com/yschimke/android-simulator/issues/259)) ([35f19d2](https://github.com/yschimke/android-simulator/commit/35f19d223eb4709065d6e21935c5872b94cb8582))


### Bug Fixes

* **sim-publish:** stage built APKs outside a hidden directory ([#265](https://github.com/yschimke/android-simulator/issues/265)) ([c2c8f2e](https://github.com/yschimke/android-simulator/commit/c2c8f2e334198ac6009e7b5462ad72654e72484c))
* **simulator:** clear a choice's chosen chip when its value is cleared ([#264](https://github.com/yschimke/android-simulator/issues/264)) ([026678d](https://github.com/yschimke/android-simulator/commit/026678d9e60bb27177191e534937906c24af45a8))
* **simulator:** give the watch Wear OS font sizes in the web Font menu ([#257](https://github.com/yschimke/android-simulator/issues/257)) ([85e9d58](https://github.com/yschimke/android-simulator/commit/85e9d58574802f592be4c61affd66149d529bd42))
* **simulator:** stop sim.coo.ee's control panel inputs growing scrollbars ([#256](https://github.com/yschimke/android-simulator/issues/256)) ([c3aef03](https://github.com/yschimke/android-simulator/commit/c3aef03078f63ecf13def18deaaaf3b5423895b9))

## [0.20.0](https://github.com/yschimke/android-simulator/compare/v0.19.0...v0.20.0) (2026-12-03)


### Features

* **simulator:** control panels for every plugin, with status lines and previews ([#255](https://github.com/yschimke/android-simulator/issues/255)) ([c26b5bb](https://github.com/yschimke/android-simulator/commit/c26b5bb4f9308523159b5c01586dba056d6f7272))
* **simulator:** preview every control panel, and diff the previews on pull requests ([#254](https://github.com/yschimke/android-simulator/issues/254)) ([7d25c3e](https://github.com/yschimke/android-simulator/commit/7d25c3e7bd3f54e195c0533b88bf7e184fa5497c))


### Bug Fixes

* **simulator:** give a background bind's connection the service's own binder ([#253](https://github.com/yschimke/android-simulator/issues/253)) ([fa2b63c](https://github.com/yschimke/android-simulator/commit/fa2b63c21290a7b6dc08c9747d94cbe08700a542))
* **simulator:** let the desktop slider send a return to an earlier value ([#251](https://github.com/yschimke/android-simulator/issues/251)) ([341c172](https://github.com/yschimke/android-simulator/commit/341c1727256a29f1c941a999a94755b7e6b86598))

## [0.19.0](https://github.com/yschimke/android-simulator/compare/v0.18.0...v0.19.0) (2026-12-02)


### Features

* **simulator:** control panels as Remote Compose documents ([#250](https://github.com/yschimke/android-simulator/issues/250)) ([b20bb61](https://github.com/yschimke/android-simulator/commit/b20bb6172c6527b428c321364fba412c5219e7f5))
* **simulator:** plugin control panels for sim.coo.ee and the desktop ([#246](https://github.com/yschimke/android-simulator/issues/246)) ([f183373](https://github.com/yschimke/android-simulator/commit/f1833739b8ff28d50c8ad0d2ce57d97d59512c08))
* **simulator:** wear-complications plugin for the Wear SDK ComplicationsManager ([#249](https://github.com/yschimke/android-simulator/issues/249)) ([2b794b7](https://github.com/yschimke/android-simulator/commit/2b794b71a7c180d5f26a2fc55572cf41c4757301))

## [0.18.0](https://github.com/yschimke/android-simulator/compare/v0.17.0...v0.18.0) (2026-12-02)


### Features

* **simulator-service:** index grouped by repository, with favourites and quick launch ([#242](https://github.com/yschimke/android-simulator/issues/242)) ([25ba9f3](https://github.com/yschimke/android-simulator/commit/25ba9f392d5ae02a232f671d4b0e77f79a52ba91))
* **simulator:** screenshots, screen recording and display settings in the web and desktop UIs ([#244](https://github.com/yschimke/android-simulator/issues/244)) ([e78672c](https://github.com/yschimke/android-simulator/commit/e78672cd74d537444282626bf8184249d6bc9dfe))


### Bug Fixes

* **simulator-service:** trust X-Forwarded-Host only behind a trusted proxy; cap the APK manifest read ([#243](https://github.com/yschimke/android-simulator/issues/243)) ([36cc17b](https://github.com/yschimke/android-simulator/commit/36cc17bad554622ea29e38307547637897d399b1))

## [0.17.0](https://github.com/yschimke/android-simulator/compare/v0.16.0...v0.17.0) (2026-12-02)


### Features

* **simulator-service:** convert APKs ahead of launch, and sleep idle sessions with resumable launch URLs ([#238](https://github.com/yschimke/android-simulator/issues/238)) ([3f5eb99](https://github.com/yschimke/android-simulator/commit/3f5eb99bb7e2e623c5e71a5e31cc4bfb4a507040))
* **simulator-service:** run Watch Face Format faces on the DWF runtime ([#240](https://github.com/yschimke/android-simulator/issues/240)) ([a7c7c1b](https://github.com/yschimke/android-simulator/commit/a7c7c1bef6ff5accb40551e67514ac8e9c6327df))

## [0.16.0](https://github.com/yschimke/android-simulator/compare/v0.15.1...v0.16.0) (2026-12-01)


### Features

* **simulator-service:** stream audio to web UI with muted-by-default visual indicator ([#234](https://github.com/yschimke/android-simulator/issues/234)) ([abe1ea4](https://github.com/yschimke/android-simulator/commit/abe1ea484da6818f5884f918965a4d85c769af99))


### Bug Fixes

* **simulator:** update framesWritten and stream FIFO atomically in submitPcm16 ([#237](https://github.com/yschimke/android-simulator/issues/237)) ([e2e45e6](https://github.com/yschimke/android-simulator/commit/e2e45e64d4d94a1d4c87596eb0c0fd9da765d0f6))

## [0.15.1](https://github.com/yschimke/android-simulator/compare/v0.15.0...v0.15.1) (2026-12-01)


### Bug Fixes

* **sim-publish:** grant pull-requests write permission to sticky comment jobs ([#233](https://github.com/yschimke/android-simulator/issues/233)) ([0f6f899](https://github.com/yschimke/android-simulator/commit/0f6f89976bd3f153cad2e826ab0fb1cbf9b0e124))

## [0.15.0](https://github.com/yschimke/android-simulator/compare/v0.14.0...v0.15.0) (2026-12-01)


### Features

* **sim-publish:** trigger PR builds from sticky comment checkbox ([#229](https://github.com/yschimke/android-simulator/issues/229)) ([f377a83](https://github.com/yschimke/android-simulator/commit/f377a83b66f30743b7b841a6c46889ddf1528ede))


### Bug Fixes

* **simulator:** always flush pending pointer move before touch up ([#230](https://github.com/yschimke/android-simulator/issues/230)) ([0b57462](https://github.com/yschimke/android-simulator/commit/0b574623330de8a15d9491f36d45db870dbc0023))
* **simulator:** fix ffmpeg-free WAV fallback, prebuffered audio, and MediaPlayer pause/restart ([#227](https://github.com/yschimke/android-simulator/issues/227)) ([e0f71ea](https://github.com/yschimke/android-simulator/commit/e0f71ea9a46178a16456f484da1c322c60f32c54))

## [0.14.0](https://github.com/yschimke/android-simulator/compare/v0.13.0...v0.14.0) (2026-12-01)


### Features

* **simulator-service:** add PR build publishing and reusable sim-publish workflow ([#210](https://github.com/yschimke/android-simulator/issues/210)) ([64bd2cb](https://github.com/yschimke/android-simulator/commit/64bd2cb30c44212521cb11ca385f0c8a8d07699a))
* **simulator:** add and publish SimulatorPlugin SPI for GMS, Firebase, and app plugins ([#211](https://github.com/yschimke/android-simulator/issues/211)) ([068cc25](https://github.com/yschimke/android-simulator/commit/068cc258ef9be6acea6db9f00e986ed95b336b12))
* **simulator:** add host audio playback and async audio codecs ([#220](https://github.com/yschimke/android-simulator/issues/220)) ([aa2e884](https://github.com/yschimke/android-simulator/commit/aa2e884f8d61e09d8dd503e3c9956a7e90a5e888))


### Bug Fixes

* **mcp:** honor launch event device names on paired simulator launches ([#219](https://github.com/yschimke/android-simulator/issues/219)) ([4e6ba75](https://github.com/yschimke/android-simulator/commit/4e6ba759d12069950c5103506ac27f9c5a906c67))
* **simulator-service:** address PR build publishing review findings ([#212](https://github.com/yschimke/android-simulator/issues/212)) ([5a10fcf](https://github.com/yschimke/android-simulator/commit/5a10fcfc28265a70136a4cc43cce50d41ceb70a6))
* **simulator:** avoid StrictMode DiskWriteViolation creating shared_prefs directory ([#224](https://github.com/yschimke/android-simulator/issues/224)) ([75ab948](https://github.com/yschimke/android-simulator/commit/75ab94845490d4e6c76e1e17c6c4124780fec027))
* **simulator:** buffer InputStream for AudioSystem WAV decoding when ffmpeg is absent ([#228](https://github.com/yschimke/android-simulator/issues/228)) ([9df474f](https://github.com/yschimke/android-simulator/commit/9df474f67b93450a053bd68eae5e78d13c50a4a3))
* **simulator:** text screenshots match emulator goldens ([#208](https://github.com/yschimke/android-simulator/issues/208)) ([f507924](https://github.com/yschimke/android-simulator/commit/f507924faa0c005a5f75571db9d0e99af44e7256))
* **wearable:** complete DataLayer tasks off the main looper to avoid runBlocking deadlocks ([#223](https://github.com/yschimke/android-simulator/issues/223)) ([d38f215](https://github.com/yschimke/android-simulator/commit/d38f2151a8c6faf18496d761b32a52368d2a41bc))
* **wearable:** keep main-looper task completion unless main thread parks ([#226](https://github.com/yschimke/android-simulator/issues/226)) ([9ccbb63](https://github.com/yschimke/android-simulator/commit/9ccbb63c9a9b41d18de8da66fca91223ff28f10a))
* **wear:** shade bundled Remote Compose player classes out of androidx.compose.remote ([#221](https://github.com/yschimke/android-simulator/issues/221)) ([2a21838](https://github.com/yschimke/android-simulator/commit/2a218382add207acde40ecba3ba04a12420aec0f))
* **wear:** suppress bindService start errors, report watch in launch event, and raise Wear back settleMs ([#225](https://github.com/yschimke/android-simulator/issues/225)) ([a5bd932](https://github.com/yschimke/android-simulator/commit/a5bd93291ca155e8951a2a025a45000e2bc1e8c5))


### Performance Improvements

* **simulator:** optimize web scrolling input, coalescing, and frame streaming ([#213](https://github.com/yschimke/android-simulator/issues/213)) ([ea59b2c](https://github.com/yschimke/android-simulator/commit/ea59b2c2c724962bc6142a2d0a62248fe11d7f3b))

## [0.13.0](https://github.com/yschimke/android-simulator/compare/v0.12.1...v0.13.0) (2026-12-01)


### Features

* **cli:** add --model to set Build.MODEL ([#202](https://github.com/yschimke/android-simulator/issues/202)) ([c6e9cea](https://github.com/yschimke/android-simulator/commit/c6e9cea7e48341d08ea5af133b4e20e62d8a6858))
* **simulator:** run AndroidX screenshot tests like an emulator ([#206](https://github.com/yschimke/android-simulator/issues/206)) ([01da18a](https://github.com/yschimke/android-simulator/commit/01da18ac7d04be3a158b32dc3333042f346b0cc5))


### Bug Fixes

* **render-run:** wait for sessions' teardown on close, and fail cleanly when the guest drops the connection ([#205](https://github.com/yschimke/android-simulator/issues/205)) ([8d8219b](https://github.com/yschimke/android-simulator/commit/8d8219b9e2d5187ce328fefdf0b8efb676d82afc))
* **simulator:** exact screen size, injected-event copy, mock file URIs ([#207](https://github.com/yschimke/android-simulator/issues/207)) ([a91d7bd](https://github.com/yschimke/android-simulator/commit/a91d7bd309b7045f6f25c686539c0342bfb38abd))

## [0.12.1](https://github.com/yschimke/android-simulator/compare/v0.12.0...v0.12.1) (2026-12-01)


### Bug Fixes

* **chromium:** start a Chromium that exits at launch once more, whatever it blamed ([#200](https://github.com/yschimke/android-simulator/issues/200)) ([7c9a36b](https://github.com/yschimke/android-simulator/commit/7c9a36bdec5ba1f27bd6fa4667f4f39b2997de19))
* **simulator:** fix clearCredentialState hang, dialog layout/dim, DataLayer LinkageError, permissions flags, and Wear naming ([#199](https://github.com/yschimke/android-simulator/issues/199)) ([f554dd3](https://github.com/yschimke/android-simulator/commit/f554dd358d69c5de07c55c59d7f1e92daf18a16a))

## [0.12.0](https://github.com/yschimke/android-simulator/compare/v0.11.0...v0.12.0) (2026-11-30)


### Features

* **render-run:** run render daemons in a jailed guest over one socket ([#195](https://github.com/yschimke/android-simulator/issues/195)) ([d682e1b](https://github.com/yschimke/android-simulator/commit/d682e1b3ccadb88f2724a711aa3b86df436d8199))
* **simulator-service:** feed an app from a GitHub repository's releases, with a version selector ([#196](https://github.com/yschimke/android-simulator/issues/196)) ([4c30ebe](https://github.com/yschimke/android-simulator/commit/4c30ebebd0f6ecdfc1579a351c34ba85c97cc602))
* **simulator-service:** responders, scenarios, and the end-to-end test in CI ([#194](https://github.com/yschimke/android-simulator/issues/194)) ([7105287](https://github.com/yschimke/android-simulator/commit/710528778e7ff200f6f06e4fbd3ae2e79ffaeb27))


### Bug Fixes

* **render-run:** replace non-file sync targets; batch have queries ([#198](https://github.com/yschimke/android-simulator/issues/198)) ([451516c](https://github.com/yschimke/android-simulator/commit/451516c11ec89d2284c7baf22e3e1c986a90a3c8))

## [0.11.0](https://github.com/yschimke/android-simulator/compare/v0.10.1...v0.11.0) (2026-11-30)


### Features

* **simulator-service:** let an app reach its own hosts through an egress proxy ([#192](https://github.com/yschimke/android-simulator/issues/192)) ([afcac09](https://github.com/yschimke/android-simulator/commit/afcac098123d215fc5ae2bae9246f3cd475942c9))

## [0.10.1](https://github.com/yschimke/android-simulator/compare/v0.10.0...v0.10.1) (2026-11-30)


### Bug Fixes

* **simulator:** link apps that reference a platform class no installed platform has ([#190](https://github.com/yschimke/android-simulator/issues/190)) ([cdd876d](https://github.com/yschimke/android-simulator/commit/cdd876d62fd90eb936e9f926567dd619d77bc112))

## [0.10.0](https://github.com/yschimke/android-simulator/compare/v0.9.0...v0.10.0) (2026-11-30)


### Features

* **simulator-service:** move the hosted simulator service here, with its own GitHub sign-in ([#189](https://github.com/yschimke/android-simulator/issues/189)) ([29f7f18](https://github.com/yschimke/android-simulator/commit/29f7f188260667e30c12f771f3fd14c56b9d7b8e))


### Bug Fixes

* **cli:** forward distribution JVM properties in session daemon, expose reload device in MCP, and update docs ([#185](https://github.com/yschimke/android-simulator/issues/185)) ([5265428](https://github.com/yschimke/android-simulator/commit/52654284305fa9dbc1f9237ba8e330334b64c3fe))
* **cli:** keep the session daemon's sockets the owner's alone, whatever the umask ([#187](https://github.com/yschimke/android-simulator/issues/187)) ([339fa61](https://github.com/yschimke/android-simulator/commit/339fa61269d40afd5b0b058ede5ac5605c268d31))

## [0.9.0](https://github.com/yschimke/android-simulator/compare/v0.8.0...v0.9.0) (2026-11-29)


### Features

* **cli:** add session daemon CLI, --pair-module, and one-flag Firebase emulator startup ([#184](https://github.com/yschimke/android-simulator/issues/184)) ([506e796](https://github.com/yschimke/android-simulator/commit/506e7961164054f81d0225e7a14d734c1494701b))
* **simulator-launch:** bound what a hostile app can cost the host, and harden the jail ([#181](https://github.com/yschimke/android-simulator/issues/181)) ([57e0663](https://github.com/yschimke/android-simulator/commit/57e0663d1053f66a0a720af0aa59caee616fe28f))


### Bug Fixes

* **mcp:** close a simulator whose launch is cancelled during initial screenshots ([#179](https://github.com/yschimke/android-simulator/issues/179)) ([33b5803](https://github.com/yschimke/android-simulator/commit/33b580323ed8111e008d64cb7a5c8a7bb44fc3d7))
* **mcp:** report the release version from android-simulator mcp serve ([#180](https://github.com/yschimke/android-simulator/issues/180)) ([da8579f](https://github.com/yschimke/android-simulator/commit/da8579fc55d4d0feb6305ba43b9f9f04aae7d19d))
* **simulator-launch:** close a jail whose JVM never started ([#182](https://github.com/yschimke/android-simulator/issues/182)) ([7f02d98](https://github.com/yschimke/android-simulator/commit/7f02d981eb6d3d033a49586e2880344099f4af50))
* **simulator:** keep the previous build's relocation inputs in the new cache entry ([#177](https://github.com/yschimke/android-simulator/issues/177)) ([84d9bcf](https://github.com/yschimke/android-simulator/commit/84d9bcfbea132da55ee7476afc0be25e59db4708))

## [0.8.0](https://github.com/yschimke/android-simulator/compare/v0.7.0...v0.8.0) (2026-11-29)


### Features

* **simulator-launch:** run a host's simulators in the desktop sandbox ([#168](https://github.com/yschimke/android-simulator/issues/168)) ([127f399](https://github.com/yschimke/android-simulator/commit/127f399ad09f47d48a199a54edecb78a64f3744a))
* **simulator-launch:** sandboxed pairs, installs and processes, over Unix-socket hubs ([#173](https://github.com/yschimke/android-simulator/issues/173)) ([31f5a5d](https://github.com/yschimke/android-simulator/commit/31f5a5d0475ec7a16a38cb7b0f3f3bb7def15e7a))
* **simulator:** app settings a device's Settings changes, held where the app reads them ([#163](https://github.com/yschimke/android-simulator/issues/163)) ([f44cebe](https://github.com/yschimke/android-simulator/commit/f44cebe7b6fe167a40ec9961dc7ba634126c92f6))
* **simulator:** per-app started/exited events, followed by CliSession's pids and isRunning ([#165](https://github.com/yschimke/android-simulator/issues/165)) ([36f14c7](https://github.com/yschimke/android-simulator/commit/36f14c769936b0450f05c9a7ea56d08cd64c7d30))


### Bug Fixes

* **host-natives:** an index PR that changes an entry's library path or files is not superseded ([#169](https://github.com/yschimke/android-simulator/issues/169)) ([9f79f9d](https://github.com/yschimke/android-simulator/commit/9f79f9dc77c75100d7f3d5ce5f61a026bdea23d1))
* **simulator-launch:** close the jail's mount, environment and converter-output escapes ([#175](https://github.com/yschimke/android-simulator/issues/175)) ([f1a026f](https://github.com/yschimke/android-simulator/commit/f1a026f752892cfe62b78fe5b18ce8dc44241705))
* **simulator:** R8-shrunk apps convert, as a constructor R8 inlined is followed through loops and branches ([#174](https://github.com/yschimke/android-simulator/issues/174)) ([e6fb9b3](https://github.com/yschimke/android-simulator/commit/e6fb9b33666233234013ee786088c5c89463f126))
* **simulator:** WebView cookie acceptance, original URLs and blockNetworkLoads reach the page ([#172](https://github.com/yschimke/android-simulator/issues/172)) ([c0bff23](https://github.com/yschimke/android-simulator/commit/c0bff234e757cabd751fd1ee2ba3ec279c005e65))

## [0.7.0](https://github.com/yschimke/android-simulator/compare/v0.6.0...v0.7.0) (2026-11-29)


### ⚠ BREAKING CHANGES

* drop Intel Mac (macOS x86_64) support ([#153](https://github.com/yschimke/android-simulator/issues/153))

### Features

* **ci:** reusable simulator-tests workflow with failure screenshots ([#161](https://github.com/yschimke/android-simulator/issues/161)) ([d49c691](https://github.com/yschimke/android-simulator/commit/d49c69135a877925049523c54111a62e9ab326f6))
* **fixtures:** shared fixtures and peers for headphones, a watch, sign-in and Home Assistant ([#142](https://github.com/yschimke/android-simulator/issues/142)) ([6169d96](https://github.com/yschimke/android-simulator/commit/6169d963473230bd1ef8647e789c56052638d173))
* **mcp:** serve the simulator_* MCP tools from android-simulator, with install.sh and self-update ([#155](https://github.com/yschimke/android-simulator/issues/155)) ([9443f80](https://github.com/yschimke/android-simulator/commit/9443f80cd6d1fc080986a3eff0fcb10b87519c01))
* **scenario:** phone-app steps, browser modes, includes and a matrix ([#137](https://github.com/yschimke/android-simulator/issues/137)) ([c4c1f6e](https://github.com/yschimke/android-simulator/commit/c4c1f6ef32c3fda8e2b9d79a666e67bcfd3df50b))
* **simulator:** android-simulator check, the common-checks suite (plan T5) ([#145](https://github.com/yschimke/android-simulator/issues/145)) ([d7fc5be](https://github.com/yschimke/android-simulator/commit/d7fc5be1ee7b07d517f1e80d2dde07903e5f7394))
* **simulator:** Chrome NetLog export of the network inspector's requests and sockets ([#154](https://github.com/yschimke/android-simulator/issues/154)) ([414df61](https://github.com/yschimke/android-simulator/commit/414df61869369b242187074e269d020dbb051381))
* **simulator:** Digital Asset Links for Restore Credentials — report, enforce or off (plan T12) ([#135](https://github.com/yschimke/android-simulator/issues/135)) ([2b24aa6](https://github.com/yschimke/android-simulator/commit/2b24aa66233627a42d2c002138c77a8656ae6f2b))
* **simulator:** Layout Inspector pick mode, and `nodeAt` for agents ([#157](https://github.com/yschimke/android-simulator/issues/157)) ([170c0ed](https://github.com/yschimke/android-simulator/commit/170c0ed859235bf66be9b8b25824d11d6766e4d6))
* **simulator:** prebuilt .simapp bundles, and real clock and Settings apps in the release ([#146](https://github.com/yschimke/android-simulator/issues/146)) ([eec1ee4](https://github.com/yschimke/android-simulator/commit/eec1ee4f351df26b444659658673c39c31d56aac))
* **simulator:** SimulatorDevice rule for device control from instrumentation tests ([#136](https://github.com/yschimke/android-simulator/issues/136)) ([e0b0e68](https://github.com/yschimke/android-simulator/commit/e0b0e68f38528713e126efb0321973e8d8e43691))
* **simulator:** WebView backed by host Chromium, and --webview (plan T10) ([#151](https://github.com/yschimke/android-simulator/issues/151)) ([2e4f0de](https://github.com/yschimke/android-simulator/commit/2e4f0de407012472c1eb5c6f14851517b84b327d))
* **simulator:** Wireshark capture (pcapng) of the app's TCP connections, tshark used when installed ([#152](https://github.com/yschimke/android-simulator/issues/152)) ([267f128](https://github.com/yschimke/android-simulator/commit/267f128077105c9f1582820d000e171691484404))
* **testing:** browser helper, type_text replace and RfcommPeer in both clients ([#141](https://github.com/yschimke/android-simulator/issues/141)) ([f4e0c6d](https://github.com/yschimke/android-simulator/commit/f4e0c6d7bec48d9c31998e2c3d095ccfc69a351e))


### Bug Fixes

* **fixtures:** peers answer events that arrived while they were starting ([#148](https://github.com/yschimke/android-simulator/issues/148)) ([80df64f](https://github.com/yschimke/android-simulator/commit/80df64f6f5de17b8c24853254f2611edd31359ce))
* **simulator:** a Layout Inspector pick cancelled while its snapshot loads stays cancelled ([#159](https://github.com/yschimke/android-simulator/issues/159)) ([5f3ae99](https://github.com/yschimke/android-simulator/commit/5f3ae9917ca9f810d7dcdcbaa7b6eabf729f35a0))
* **simulator:** Layout Inspector picks in drawing order, from the snapshot taken for the pick ([#158](https://github.com/yschimke/android-simulator/issues/158)) ([ef1360b](https://github.com/yschimke/android-simulator/commit/ef1360b5b86934cf04ef1caa34b9d88ffc4085dc))
* **simulator:** network inspector bounds gzip inflation and refreshes its window under steady traffic ([#134](https://github.com/yschimke/android-simulator/issues/134)) ([385709e](https://github.com/yschimke/android-simulator/commit/385709e9edea80220a92787f7d56fbe32f2f8a65))
* **simulator:** one LocationManager for every context, and the car host caps a place list at 6 ([#139](https://github.com/yschimke/android-simulator/issues/139)) ([a06bc97](https://github.com/yschimke/android-simulator/commit/a06bc971f1816219e7419f89d3c43f137aecf3f4))
* **simulator:** pcap capture finishes on exit, and a stalled tshark summary times out ([#156](https://github.com/yschimke/android-simulator/issues/156)) ([1cb874e](https://github.com/yschimke/android-simulator/commit/1cb874ece9f442d037f4e11d82eea15b5e266dd7))
* **simulator:** scenario launch overrides and device-scoped event waits ([#143](https://github.com/yschimke/android-simulator/issues/143)) ([cfcd003](https://github.com/yschimke/android-simulator/commit/cfcd003227b630df33da8e204707882c491b0b4e))
* **system-apps:** the clock keeps its alarms when its activity goes, and tidies up after a ring ([#160](https://github.com/yschimke/android-simulator/issues/160)) ([1a7b2e5](https://github.com/yschimke/android-simulator/commit/1a7b2e55fede1071db0605368de0d31c0e3a2ef6))


### Performance Improvements

* **build,browser:** compile Kotlin in the Gradle daemon; headless launches take chrome-headless-shell ([#149](https://github.com/yschimke/android-simulator/issues/149)) ([8eca002](https://github.com/yschimke/android-simulator/commit/8eca00211a8b967c3544c21bf146d3799a4f10ef))


### Build System

* drop Intel Mac (macOS x86_64) support ([#153](https://github.com/yschimke/android-simulator/issues/153)) ([8f1d39d](https://github.com/yschimke/android-simulator/commit/8f1d39dfe26b64653d6a50514f8dd21aedcea797))

## [0.6.0](https://github.com/yschimke/android-simulator/compare/v0.5.0...v0.6.0) (2026-11-29)


### Features

* **clients:** display= on every UI helper, and info and wait-still take a display ([#122](https://github.com/yschimke/android-simulator/issues/122)) ([a260630](https://github.com/yschimke/android-simulator/commit/a260630b1291c7ba087a9ecb74f369d64c9164c5))
* Python and Kotlin client libraries for testing apps in the simulator (plan T1) ([#107](https://github.com/yschimke/android-simulator/issues/107)) ([e4acdce](https://github.com/yschimke/android-simulator/commit/e4acdceeebb2e2e0cdddbef7c5abdbb26a96bc71))
* **samples:** a Google Maps sample app, and a real MapView no longer crashes the simulator ([#127](https://github.com/yschimke/android-simulator/issues/127)) ([5e56145](https://github.com/yschimke/android-simulator/commit/5e56145ba80ac95021882254164e1565fdd4b410))
* **simulator:** --browser script and host, and AppAuth sign-in reaches the app ([#105](https://github.com/yschimke/android-simulator/issues/105)) ([72ee9e1](https://github.com/yschimke/android-simulator/commit/72ee9e11be15380417e70f79f9d400e642767436))
* **simulator:** --control stdio has no window unless --window; car host reads the top template through public API ([#102](https://github.com/yschimke/android-simulator/issues/102)) ([b4bfb18](https://github.com/yschimke/android-simulator/commit/b4bfb18007c23fbdd36afba467b5bac023451daf))
* **simulator:** --map-tiles draws OpenStreetMap tiles under Google Maps and the car map ([#123](https://github.com/yschimke/android-simulator/issues/123)) ([b4914d7](https://github.com/yschimke/android-simulator/commit/b4914d7c26816e3d139fea5e500b30ecf1a09174))
* **simulator:** --state fixtures set launch flags and start services (plan T2) ([#117](https://github.com/yschimke/android-simulator/issues/117)) ([56f9977](https://github.com/yschimke/android-simulator/commit/56f997755483b80b39e9b57b54fe8f6c1093a1e2))
* **simulator:** a browser on the device, backed by host Chromium, by default (--browser device) ([#113](https://github.com/yschimke/android-simulator/issues/113)) ([34fcf9e](https://github.com/yschimke/android-simulator/commit/34fcf9eb5bee3983fbed511d403d62e42a123990))
* **simulator:** AI glasses D-pad device, and a glasses window's arrow keys play touchpad strokes ([#116](https://github.com/yschimke/android-simulator/issues/116)) ([bbb127e](https://github.com/yschimke/android-simulator/commit/bbb127e34fbd6045cfe3257bcd0ec5ae0fea74ba))
* **simulator:** AI glasses touchpad: touchpad strokes move a Glimmer app's focus and click ([#110](https://github.com/yschimke/android-simulator/issues/110)) ([5931bee](https://github.com/yschimke/android-simulator/commit/5931beeda9c6a95665e3df773ad827066a15d020))
* **simulator:** car host answers startCarApp, draws a PlaceListMapTemplate's places, and a restart keeps runtime permissions ([#108](https://github.com/yschimke/android-simulator/issues/108)) ([84926b7](https://github.com/yschimke/android-simulator/commit/84926b777b7f414a6dac0c7de0337dda93b672d7))
* **simulator:** network inspector for OkHttp 5, HAR export, and Tools → Network / Layout Inspector windows ([#133](https://github.com/yschimke/android-simulator/issues/133)) ([3fb3e40](https://github.com/yschimke/android-simulator/commit/3fb3e40abb8dd2c3e759da751e7446858392304b))
* **simulator:** peers, device behaviour as processes from a fixture (plan T3) ([#126](https://github.com/yschimke/android-simulator/issues/126)) ([312f544](https://github.com/yschimke/android-simulator/commit/312f544b1ee92e8ff385781629ca0b2de1188b81))
* **simulator:** RFCOMM sockets to Bluetooth devices the test plays (plan T4) ([#109](https://github.com/yschimke/android-simulator/issues/109)) ([a9e83cc](https://github.com/yschimke/android-simulator/commit/a9e83cc67dfe06a858b844148f9167f6ab1b1651))
* **simulator:** stand-ins for the apps a device comes with ([#132](https://github.com/yschimke/android-simulator/issues/132)) ([54833c1](https://github.com/yschimke/android-simulator/commit/54833c1723d39314f9c6ac68a795deb00a130755))
* **simulator:** USB devices with removable storage, and Bluetooth audio devices connecting ([#103](https://github.com/yschimke/android-simulator/issues/103)) ([6b75902](https://github.com/yschimke/android-simulator/commit/6b75902147732264ff0cf7cbe9eb6332281eddbd))


### Bug Fixes

* **bluetooth:** queue RFCOMM writes off the simulator's main thread ([#114](https://github.com/yschimke/android-simulator/issues/114)) ([6629c7b](https://github.com/yschimke/android-simulator/commit/6629c7b35ab2a4ce95c02e60f9ef2d6b220c83c0))
* **clients:** keep the touchpad gesture when only durationMs is given ([#111](https://github.com/yschimke/android-simulator/issues/111)) ([4f79302](https://github.com/yschimke/android-simulator/commit/4f79302eb68b97b86c518cca6b2540202e245615))
* **simulator:** --browser host starts on GitHub's runners, and catches a popup's first navigation ([#112](https://github.com/yschimke/android-simulator/issues/112)) ([01e428b](https://github.com/yschimke/android-simulator/commit/01e428ba43c9655a72ed53d941935fabc9c52b6f))
* **simulator:** a peer's own wait still delays its reply ([#128](https://github.com/yschimke/android-simulator/issues/128)) ([f1b452b](https://github.com/yschimke/android-simulator/commit/f1b452b52a436ab5ce9138b097ce330742c8e2f0))
* **simulator:** a stopped launch ends fixture setup steps and a service's whole tree ([#121](https://github.com/yschimke/android-simulator/issues/121)) ([76791d9](https://github.com/yschimke/android-simulator/commit/76791d9fda3e242170d6b66410e89bd72c82c521))
* **simulator:** car host accepts any app's host validator and draws templates with distance spans ([#99](https://github.com/yschimke/android-simulator/issues/99)) ([e13de17](https://github.com/yschimke/android-simulator/commit/e13de171a28186baf1093c01d5dafdb26ebfbbab))
* **simulator:** device browser — no tab lock across DevTools calls; a browser's result reaches its caller ([#118](https://github.com/yschimke/android-simulator/issues/118)) ([0f2429d](https://github.com/yschimke/android-simulator/commit/0f2429d72e2a9d44738034f2063dc843b9c1f6c6))
* **simulator:** glimmer and xr displays, glasses and headset features as Google's emulators have them ([#104](https://github.com/yschimke/android-simulator/issues/104)) ([80a2f34](https://github.com/yschimke/android-simulator/commit/80a2f3434ffee5954261995da880a1e730b5446f))
* **simulator:** launcher lifecycle stays out of the app, and Firebase admin actions use the emulator's project ([#98](https://github.com/yschimke/android-simulator/issues/98)) ([c40e7fe](https://github.com/yschimke/android-simulator/commit/c40e7fe48a1f4d9d9dcdb4aed0840731df01f7a9))
* **simulator:** map tiles cached per URL template, back-off covers queued fetches, a still map retries ([#124](https://github.com/yschimke/android-simulator/issues/124)) ([246bb53](https://github.com/yschimke/android-simulator/commit/246bb5345abe5184386c05a6f4be6d3603ae2938))
* **simulator:** real pipes across apps, and cover what another app reaches in an app's :remote process ([#97](https://github.com/yschimke/android-simulator/issues/97)) ([38b3e15](https://github.com/yschimke/android-simulator/commit/38b3e155c53c0b9ea7be00e05a4518fd510486b0))

## [0.5.0](https://github.com/yschimke/android-simulator/compare/v0.4.0...v0.5.0) (2026-11-29)


### Features

* **simulator:** --state include and per-device sections, auth userId, named engine defaults ([#92](https://github.com/yschimke/android-simulator/issues/92)) ([e6667ff](https://github.com/yschimke/android-simulator/commit/e6667ff3fc6c60de558d9cd36e5582c96aab7ac6))
* **simulator:** an app's other processes in JVMs of their own, and PendingIntents, file descriptors, death and visibility across apps ([#86](https://github.com/yschimke/android-simulator/issues/86)) ([f1a6436](https://github.com/yschimke/android-simulator/commit/f1a6436094e0b925eb20888a69e3b5f96ca18697))
* **simulator:** apps on one device share a MediaStore and pass binders to each other ([#75](https://github.com/yschimke/android-simulator/issues/75)) ([8068bf7](https://github.com/yschimke/android-simulator/commit/8068bf7fc45b253ddf4ad75dd8330de9e0ca0246))
* **simulator:** car form factor, glasses for a Glimmer app's phone half, XR features ([#87](https://github.com/yschimke/android-simulator/issues/87)) ([a522b3e](https://github.com/yschimke/android-simulator/commit/a522b3ea0451b629083ba43a3b0b099187897718))
* **simulator:** compile a --project reload's .kt edits in a warm Kotlin compiler ([#74](https://github.com/yschimke/android-simulator/issues/74)) ([b413c80](https://github.com/yschimke/android-simulator/commit/b413c80e5483f61128e81e3caf311c400dbc3138))
* **simulator:** configure desk-clock complications and styles, and feed them the desktop's weather, battery and time ([#73](https://github.com/yschimke/android-simulator/issues/73)) ([848b073](https://github.com/yschimke/android-simulator/commit/848b073cc6695e271154084ebd29d6eed77256a1))
* **simulator:** preset device state with --state, and make the Play services engines' defaults overridable ([#79](https://github.com/yschimke/android-simulator/issues/79)) ([a7754b6](https://github.com/yschimke/android-simulator/commit/a7754b6d9e85928a066ccb30a3271d8c9ee7277c))
* **simulator:** Restore Credentials, backup and restore to a new phone, Sign in with Google ([#78](https://github.com/yschimke/android-simulator/issues/78)) ([8309acd](https://github.com/yschimke/android-simulator/commit/8309acd0c55d3157227b89bf188b7ee935267f66))
* **simulator:** run a project's androidTest suite from the class overlay (--android-test) ([#72](https://github.com/yschimke/android-simulator/issues/72)) ([e1d7bfe](https://github.com/yschimke/android-simulator/commit/e1d7bfec77dcfc2123d4a461765cd5eeff0699aa))
* **simulator:** turn accessibility on when a test connects UiAutomation ([#88](https://github.com/yschimke/android-simulator/issues/88)) ([186e22e](https://github.com/yschimke/android-simulator/commit/186e22eb5a65d1d5ff76707777852a5176dd98f6))
* **simulator:** warm-compile --android-test edits, across compilations in order ([#84](https://github.com/yschimke/android-simulator/issues/84)) ([7353625](https://github.com/yschimke/android-simulator/commit/7353625c7226a5c81997ba8910353475670b899d))
* **simulator:** watch face on your desk: `open`, the desk clock, screensavers and stills ([#69](https://github.com/yschimke/android-simulator/issues/69)) ([d72fa1e](https://github.com/yschimke/android-simulator/commit/d72fa1e961c7b8797d4c32c35b9bb52f957b3a91))


### Bug Fixes

* **simulator:** --app and other value flags no longer read as the APK; productId and markerId apart from the request id ([#95](https://github.com/yschimke/android-simulator/issues/95)) ([267601d](https://github.com/yschimke/android-simulator/commit/267601d4ae1dd1a9b645cc206d31b372df7c3f23))
* **simulator:** car host marks a selectable list's new selection itself ([#94](https://github.com/yschimke/android-simulator/issues/94)) ([7628e06](https://github.com/yschimke/android-simulator/commit/7628e06c0c5d7585968fabc3cbf55b901267c660))
* **simulator:** car host selects rows of a selectable list ([#90](https://github.com/yschimke/android-simulator/issues/90)) ([866cd85](https://github.com/yschimke/android-simulator/commit/866cd85d5da39417e2eb184918a42dd7d5bbdbc3))
* **simulator:** display changes re-create an activity through the app's AppComponentFactory ([#89](https://github.com/yschimke/android-simulator/issues/89)) ([c1f6220](https://github.com/yschimke/android-simulator/commit/c1f6220e3a7f793c881fdf322c441ecd3bbcb642))
* **simulator:** Filament frames reach the Surface upright and in the right colours ([#71](https://github.com/yschimke/android-simulator/issues/71)) ([0980c4e](https://github.com/yschimke/android-simulator/commit/0980c4ed193103a3855bf13f4fc4b212727047e9))
* **simulator:** Kable BLE connects work, and R8-merged code referencing optional libraries verifies ([#93](https://github.com/yschimke/android-simulator/issues/93)) ([32e8b9e](https://github.com/yschimke/android-simulator/commit/32e8b9ec399a289107fce7c8c3aaf7d56aa9339c))
* **simulator:** live reload overlays a KMP module's Android target classes ([#68](https://github.com/yschimke/android-simulator/issues/68)) ([6d32e77](https://github.com/yschimke/android-simulator/commit/6d32e779987b3cff6e5e1c053a2e395b318318c0))
* **simulator:** match a WFF face's slot defaults by id, or by position among all its slots ([#82](https://github.com/yschimke/android-simulator/issues/82)) ([620e2ae](https://github.com/yschimke/android-simulator/commit/620e2aece9f8deba4718babffe765b0009224290))
* **simulator:** MediaStore grants across apps, service calls on binder threads ([#77](https://github.com/yschimke/android-simulator/issues/77)) ([4ef603b](https://github.com/yschimke/android-simulator/commit/4ef603bc0ba97ced0b8da0a1db12e00801f0b9fe))
* **simulator:** run Watch Face Format faces on the desk clock: hasCode detection, the runtime from an emulator, and face-aware complication defaults ([#81](https://github.com/yschimke/android-simulator/issues/81)) ([22103dc](https://github.com/yschimke/android-simulator/commit/22103dcc01253e8f5547a7ebe6593af084cf1227))
* **simulator:** warm compile checks inherited overloads and platform types ([#91](https://github.com/yschimke/android-simulator/issues/91)) ([5abc305](https://github.com/yschimke/android-simulator/commit/5abc305e3bbde70cf39fef1d29e95e737ff606ad))
* **simulator:** warm compile watches sources configured outside src/ ([#76](https://github.com/yschimke/android-simulator/issues/76)) ([789c368](https://github.com/yschimke/android-simulator/commit/789c36842d6cf23159781444ef0c140a8c19b8c4))


### Performance Improvements

* **simulator:** copy unchanged classes into converted jars without recompressing ([#85](https://github.com/yschimke/android-simulator/issues/85)) ([ab61df8](https://github.com/yschimke/android-simulator/commit/ab61df89d905b211053616ead3fbb4f0e390e4b7))

## [0.4.0](https://github.com/yschimke/android-simulator/compare/v0.3.0...v0.4.0) (2026-11-28)


### Features

* **simulator:** add emulator-style system image profiles (--image) and API-level capability gating ([#55](https://github.com/yschimke/android-simulator/issues/55)) ([eaea7ea](https://github.com/yschimke/android-simulator/commit/eaea7ea7b8b69a8d3aa7228540bbdf15b7543464))
* **simulator:** add modular Ads & Ad ID simulation (:simulator-gms-ads) ([#49](https://github.com/yschimke/android-simulator/issues/49)) ([cddcedb](https://github.com/yschimke/android-simulator/commit/cddcedb7552e7968d962ae0b4a973174121ca61f))
* **simulator:** add modular Code Scanner & Document Scanner simulation (:simulator-gms-scanner) ([#46](https://github.com/yschimke/android-simulator/issues/46)) ([4d9ba33](https://github.com/yschimke/android-simulator/commit/4d9ba33d93000c98f6442b4766786d59f2aee0bf))
* **simulator:** add modular Google Cast simulation (:simulator-gms-cast) ([#51](https://github.com/yschimke/android-simulator/issues/51)) ([29fdc38](https://github.com/yschimke/android-simulator/commit/29fdc38ffc09e091b7c7f7ce8e3dc594bed6f932))
* **simulator:** add modular Health Connect simulation (:simulator-health-connect) ([#54](https://github.com/yschimke/android-simulator/issues/54)) ([45e6d79](https://github.com/yschimke/android-simulator/commit/45e6d7927b0a9c17a4f3bd14c5f3c6299653b861))
* **simulator:** add modular Home, Matter, and Thread simulation (:simulator-gms-home) ([#52](https://github.com/yschimke/android-simulator/issues/52)) ([190a60d](https://github.com/yschimke/android-simulator/commit/190a60de5c2efbe57623804c4493f88d376d2087))
* **simulator:** add modular Nearby Connections simulation (:simulator-gms-nearby) ([#53](https://github.com/yschimke/android-simulator/issues/53)) ([5e654a2](https://github.com/yschimke/android-simulator/commit/5e654a205662887e8c1f02c20b172617c9271efd))
* **simulator:** add ProviderInstaller, Install Referrer, Trusted Time, and Block Store (:simulator-gms-utilities) ([#50](https://github.com/yschimke/android-simulator/issues/50)) ([21229b4](https://github.com/yschimke/android-simulator/commit/21229b4a7ff466206bd7ac245c8e67ba786d70a8))
* **simulator:** finish the desktop sandbox's phase 2: faster launch, --blockers, loopback, Seatbelt ([#63](https://github.com/yschimke/android-simulator/issues/63)) ([7e75c0d](https://github.com/yschimke/android-simulator/commit/7e75c0ddadfe1859efef1e6431602895c0838e78))
* **simulator:** install an APK as a desktop app with its own launcher ([#56](https://github.com/yschimke/android-simulator/issues/56)) ([96814d3](https://github.com/yschimke/android-simulator/commit/96814d301623dbddfa12b0d6486d9018e345b45e))
* **simulator:** publish the CLI as deb, msi and dmg installers and an Arch package ([#61](https://github.com/yschimke/android-simulator/issues/61)) ([53e651e](https://github.com/yschimke/android-simulator/commit/53e651e7eda3b148d19c5d38928aa65af57e841b))
* **simulator:** recommend bubblewrap with the .deb, and find Android Studio's SDK for installed copies ([#67](https://github.com/yschimke/android-simulator/issues/67)) ([273eb36](https://github.com/yschimke/android-simulator/commit/273eb3691db2d6f280f04c08f1742d6313e63159))
* **simulator:** sandbox --desktop apps with bubblewrap, their network through a proxy ([#48](https://github.com/yschimke/android-simulator/issues/48)) ([fae391f](https://github.com/yschimke/android-simulator/commit/fae391f4c98be2301c4f2fb2a4d22d4340beff06))
* start a bundle's installs only when needed (lazyInstalls) ([#45](https://github.com/yschimke/android-simulator/issues/45)) ([549f86d](https://github.com/yschimke/android-simulator/commit/549f86d60591703baa75a2a11d35d7b13304c4e0))


### Bug Fixes

* **simulator:** apply a resource package's typeIdOffset when merging split tables ([#44](https://github.com/yschimke/android-simulator/issues/44)) ([eda124c](https://github.com/yschimke/android-simulator/commit/eda124c05ef50fa726c2e965dc0437abf3e60882))
* **simulator:** keep install options for desktop run, and guard Windows shortcuts ([#59](https://github.com/yschimke/android-simulator/issues/59)) ([7f87d10](https://github.com/yschimke/android-simulator/commit/7f87d1001df23e54c5e0b6363672d542a105e4a0))
* **simulator:** let a StatFs registration made after a host lookup take effect ([#58](https://github.com/yschimke/android-simulator/issues/58)) ([a6477b7](https://github.com/yschimke/android-simulator/commit/a6477b711c954bb052020805cea74b2eab8cdfa3))
* **simulator:** read the Windows launch.cmd as UTF-8 ([#60](https://github.com/yschimke/android-simulator/issues/60)) ([b3e0422](https://github.com/yschimke/android-simulator/commit/b3e0422a2af0c329025d61bf1c4739399ab0049b))
* **simulator:** repair merge syntax errors and clean up GMS/Play module layout ([#62](https://github.com/yschimke/android-simulator/issues/62)) ([891f4cd](https://github.com/yschimke/android-simulator/commit/891f4cda8a51d930e0085ed65751400a9fe738c3))
* **simulator:** run Google Calculator from an APKMirror bundle ([#57](https://github.com/yschimke/android-simulator/issues/57)) ([95284ca](https://github.com/yschimke/android-simulator/commit/95284ca20202285df74e01c148ada0c3756bc4b5))


### Performance Improvements

* **simulator:** make the library relocation pass incremental ([#66](https://github.com/yschimke/android-simulator/issues/66)) ([5c003c9](https://github.com/yschimke/android-simulator/commit/5c003c949b03832df3168490b790d3e6ac20f751))
* **simulator:** reuse classes of unchanged dex files in incremental APK conversion ([#64](https://github.com/yschimke/android-simulator/issues/64)) ([eceb4fc](https://github.com/yschimke/android-simulator/commit/eceb4fc97ef28e39dd98cc0013a4627e56616402))

## [0.3.0](https://github.com/yschimke/android-simulator/compare/v0.2.0...v0.3.0) (2026-11-28)


### Features

* publish simulator-launch with AppSimulatorLauncher for host processes ([#23](https://github.com/yschimke/android-simulator/issues/23)) ([d6ff377](https://github.com/yschimke/android-simulator/commit/d6ff377dde08616f482c0617fbc35bc0dfaa0b04))
* **simulator:** add modular Google Pay & Wallet simulation (:simulator-gms-pay) ([#31](https://github.com/yschimke/android-simulator/issues/31)) ([f071e41](https://github.com/yschimke/android-simulator/commit/f071e41806879cb5ca6f12b8d81f1f100e5a3bf4))
* **simulator:** add modular Play Core In-App Updates & Reviews simulation (:simulator-play-core) ([#32](https://github.com/yschimke/android-simulator/issues/32)) ([ebdbc14](https://github.com/yschimke/android-simulator/commit/ebdbc142bdb72597e8af99aef2c1e724ed28c036))
* **simulator:** install a directory of APKs, each started when needed (--apps) ([#39](https://github.com/yschimke/android-simulator/issues/39)) ([3c08909](https://github.com/yschimke/android-simulator/commit/3c08909a5de6ca5fd8592aed53607cfcfd195ab4))
* **simulator:** report an APK's real signing certificates from the PackageManager ([#29](https://github.com/yschimke/android-simulator/issues/29)) ([cb66c63](https://github.com/yschimke/android-simulator/commit/cb66c6319dc4752ab3b472e3fae5747aabcc9e50))
* **simulator:** Rive's Compose API renders on macOS, over ANGLE ([#33](https://github.com/yschimke/android-simulator/issues/33)) ([6e363ed](https://github.com/yschimke/android-simulator/commit/6e363ed48b52a7d8455a1494ef29da19b8185717))
* **simulator:** run a launcher APK as the phone's home screen (--home) ([#38](https://github.com/yschimke/android-simulator/issues/38)) ([a8e8777](https://github.com/yschimke/android-simulator/commit/a8e877796ac13daa54d816614547f113f82ce3d1))
* **simulator:** run an app as a desktop app (--desktop), phase 1 ([#41](https://github.com/yschimke/android-simulator/issues/41)) ([3f0565d](https://github.com/yschimke/android-simulator/commit/3f0565df34351c6bf3c0cd6c16a90e54048f8f02))
* **simulator:** run split APKs (.apks, .apkm, .xapk) by merging them into one ([#40](https://github.com/yschimke/android-simulator/issues/40)) ([1fadc6d](https://github.com/yschimke/android-simulator/commit/1fadc6dc1bf7728059eb2d74d56ca569ec1b2110))


### Bug Fixes

* **simulator-gms-maps:** avoid wrapper hashCode recursion and use horizontal extent for visibleBounds ([#36](https://github.com/yschimke/android-simulator/issues/36)) ([76911f7](https://github.com/yschimke/android-simulator/commit/76911f70f25e91fea1458258b02462ce6dd31e18))
* **simulator-gms-maps:** preserve antimeridian visible bounds and shadow overlay equals/hashCode ([#30](https://github.com/yschimke/android-simulator/issues/30)) ([2e5df6d](https://github.com/yschimke/android-simulator/commit/2e5df6dcef915252b4b0e26a9f2e3334a3072469))
* **simulator:** answer StorageManager as a device with one internal volume ([#27](https://github.com/yschimke/android-simulator/issues/27)) ([4bb3954](https://github.com/yschimke/android-simulator/commit/4bb3954b8a9ad900ab0d4a8473f8d252e22d7143))
* **simulator:** keep Shift on desktop keys and recover a cut-off profile save ([#43](https://github.com/yschimke/android-simulator/issues/43)) ([52bda66](https://github.com/yschimke/android-simulator/commit/52bda66723e0422ed80155c40769e250127bbfcd))
* **simulator:** let an on-demand app's exit end its session under --project ([#42](https://github.com/yschimke/android-simulator/issues/42)) ([fbe16ec](https://github.com/yschimke/android-simulator/commit/fbe16ec41fdd05bfbf47e18d3835d55eb89d35b3))

## [0.2.0](https://github.com/yschimke/android-simulator/compare/v0.1.0...v0.2.0) (2026-11-28)


### Features

* add a host-natives recipe for Filament's filament-jni ([#6434](https://github.com/yschimke/android-simulator/issues/6434)) ([b8179e2](https://github.com/yschimke/android-simulator/commit/b8179e261dd2435f2a10b7d8227c42762033352c))
* add Wear OS global status bar support to simulator ([#6738](https://github.com/yschimke/android-simulator/issues/6738)) ([75b348d](https://github.com/yschimke/android-simulator/commit/75b348dcdc569cb8a4a76b2c55671842d37a2cf5))
* answer Android Studio's Wear run configurations and host androidx watch faces ([#6373](https://github.com/yschimke/android-simulator/issues/6373)) ([16fe66b](https://github.com/yschimke/android-simulator/commit/16fe66b08d8567674f773988e44b1595c30929f1))
* app-hosted widgets, frame-commit callbacks and am wait-for-broadcast-idle in the simulator ([#6715](https://github.com/yschimke/android-simulator/issues/6715)) ([3e26f1c](https://github.com/yschimke/android-simulator/commit/3e26f1c2b3da3e58e8c1a8cd9fdf27b5ac43d218))
* audio files and codecs in the simulator, test-APK context and assets ([#6703](https://github.com/yschimke/android-simulator/issues/6703)) ([672a6b3](https://github.com/yschimke/android-simulator/commit/672a6b3a0463ea3db3f6b4ebb1d928560fa16014))
* build filament-jni for macOS on ANGLE ([#6448](https://github.com/yschimke/android-simulator/issues/6448)) ([96a25e4](https://github.com/yschimke/android-simulator/commit/96a25e4be4e598081587d96baa68bfd2c7ac145b))
* **cli:** a `permissions` command to deny runtime permissions in the simulator ([#6265](https://github.com/yschimke/android-simulator/issues/6265)) ([d1d95a8](https://github.com/yschimke/android-simulator/commit/d1d95a82ef8cf8ea044da3ecc9fae01e81be6a44))
* **cli:** a home screen with app widgets for the simulator ([#6280](https://github.com/yschimke/android-simulator/issues/6280)) ([39b3a21](https://github.com/yschimke/android-simulator/commit/39b3a218f7765627e0229740eac6877afb2ce067))
* **cli:** a Wear OS system UI for the simulator, with tiles, widgets and health data ([#6281](https://github.com/yschimke/android-simulator/issues/6281)) ([3c99ec6](https://github.com/yschimke/android-simulator/commit/3c99ec67e97b5b710d33b3b71240268dd80319ef))
* **cli:** adb equivalents for the simulator's control channel ([#6268](https://github.com/yschimke/android-simulator/issues/6268)) ([04ce59b](https://github.com/yschimke/android-simulator/commit/04ce59b654a5813dbdd5f5d6918cf72ab2c74c56))
* **cli:** an agent-played Wearable Data Layer peer for a single app (--data-layer agent) ([#6288](https://github.com/yschimke/android-simulator/issues/6288)) ([e9b2893](https://github.com/yschimke/android-simulator/commit/e9b2893f3353efd4694d5d50e64518ad11e36b89))
* **cli:** announce the launch --adb device on the control channel ([#6313](https://github.com/yschimke/android-simulator/issues/6313)) ([0da7216](https://github.com/yschimke/android-simulator/commit/0da72166cff6002f12849a0e50eb3e85c7670afc))
* **cli:** answer biometric, voice-input and Credential Manager prompts, and provide AndroidKeyStore in the simulator ([#6322](https://github.com/yschimke/android-simulator/issues/6322)) ([7842a62](https://github.com/yschimke/android-simulator/commit/7842a62259e02fcf0aa71ef79602aff663252722))
* **cli:** answer document, photo and camera pickers and share-sheet handoffs in the simulator ([#6319](https://github.com/yschimke/android-simulator/issues/6319)) ([f0252db](https://github.com/yschimke/android-simulator/commit/f0252db2e10cb1e61d15810f391656afc1a995a1))
* **cli:** answer runtime permission requests as a device's permission controller does ([#6299](https://github.com/yschimke/android-simulator/issues/6299)) ([594cd89](https://github.com/yschimke/android-simulator/commit/594cd89056eef885c593dee461e653d3a18bd445))
* **cli:** App Actions, in-memory AppSearch, and App Functions in the simulator ([#6326](https://github.com/yschimke/android-simulator/issues/6326)) ([f635b69](https://github.com/yschimke/android-simulator/commit/f635b6979d2799fc21c0c6a11cf22580a24bd8ad))
* **cli:** ChannelClient and main-looper task completion in the simulated Data Layer ([#6298](https://github.com/yschimke/android-simulator/issues/6298)) ([9dc91c2](https://github.com/yschimke/android-simulator/commit/9dc91c22f505225239fb63b39f232185ea18229e))
* **cli:** CompanionDeviceManager associations and live remote-interaction status in the simulator ([#6302](https://github.com/yschimke/android-simulator/issues/6302)) ([bdd4caf](https://github.com/yschimke/android-simulator/commit/bdd4caf9f1926434c04872cebe228a024723e20f))
* **cli:** describe a launch as devices and their apps (--app device:apk) ([#6332](https://github.com/yschimke/android-simulator/issues/6332)) ([d753383](https://github.com/yschimke/android-simulator/commit/d75338354a81da3763eaeaedada1c9da306a90d2))
* **cli:** fire alarms, run jobs and downloads, and check foreground-service deadlines in the simulator ([#6321](https://github.com/yschimke/android-simulator/issues/6321)) ([8482314](https://github.com/yschimke/android-simulator/commit/84823144a3f9a31ef9f5c39aee295628af2626f3))
* **cli:** Google Play services availability in the simulator ([#6295](https://github.com/yschimke/android-simulator/issues/6295)) ([5d5b3cf](https://github.com/yschimke/android-simulator/commit/5d5b3cfe4a02fe253405f4424de4e2faa9905e31))
* **cli:** launch an APK in Robolectric's simulator ([#6240](https://github.com/yschimke/android-simulator/issues/6240)) ([04149bc](https://github.com/yschimke/android-simulator/commit/04149bc8198fc7e42447e973f59b30101d840645))
* **cli:** launch Wear OS, Glimmer and Android XR apps on their own displays ([#6271](https://github.com/yschimke/android-simulator/issues/6271)) ([99571a8](https://github.com/yschimke/android-simulator/commit/99571a88fd4166f697b731e2d6da617d26c450e7))
* **cli:** live reload a launched app from its Gradle project ([#6308](https://github.com/yschimke/android-simulator/issues/6308)) ([a5084ad](https://github.com/yschimke/android-simulator/commit/a5084ada3801a351f73c1acd77384b9bde7df271))
* **cli:** multiple displays in the simulator ([#6274](https://github.com/yschimke/android-simulator/issues/6274)) ([9654313](https://github.com/yschimke/android-simulator/commit/965431380502f7eb1f0da4a46b530317dec61c81))
* **cli:** network, Wi-Fi and Bluetooth modes in the simulator ([#6286](https://github.com/yschimke/android-simulator/issues/6286)) ([22af811](https://github.com/yschimke/android-simulator/commit/22af811768db6c5ed555c28e30ea9d79d4caa6bb))
* **cli:** pair a phone and a Wear OS APK over a simulated Data Layer ([#6269](https://github.com/yschimke/android-simulator/issues/6269)) ([2391e80](https://github.com/yschimke/android-simulator/commit/2391e807596bdc7131db4b828c58c84d031e71ee))
* **cli:** prefix each paired simulator's log lines with its device ([#6293](https://github.com/yschimke/android-simulator/issues/6293)) ([9cfd557](https://github.com/yschimke/android-simulator/commit/9cfd55769f45b1bb74ab528a71e70cc033eab7a4))
* **cli:** resize, foldable postures, rotation and device state in the simulator ([#6270](https://github.com/yschimke/android-simulator/issues/6270)) ([8f9cfe9](https://github.com/yschimke/android-simulator/commit/8f9cfe98d15dfdc244284c79b8831fcf0117886a))
* **cli:** restart and update a launched simulator, with a warm standby JVM ([#6307](https://github.com/yschimke/android-simulator/issues/6307)) ([b1f01b6](https://github.com/yschimke/android-simulator/commit/b1f01b67bb649d513d03380b491746382f2c967f))
* **cli:** run several apps on one simulated device, with cross-app App Functions calls ([#6329](https://github.com/yschimke/android-simulator/issues/6329)) ([f8c652f](https://github.com/yschimke/android-simulator/commit/f8c652fe3ebc4b17f1f26251fed7f6795352f2ff))
* **cli:** run the simulator as a device adb and Android Studio see (launch --adb) ([#6300](https://github.com/yschimke/android-simulator/issues/6300)) ([399dd9b](https://github.com/yschimke/android-simulator/commit/399dd9b88dfc187ad4c7b2c2461cc9c7c1f7cc8d))
* **cli:** split the simulator out into an android-simulator command ([#6574](https://github.com/yschimke/android-simulator/issues/6574)) ([b0f699e](https://github.com/yschimke/android-simulator/commit/b0f699e3c1a34ce20d5d9dae7846f5acba8578ae))
* **cli:** Wear ambient mode, screen power and tilt-to-wake in the simulator ([#6290](https://github.com/yschimke/android-simulator/issues/6290)) ([7698f57](https://github.com/yschimke/android-simulator/commit/7698f575663fb37d45bfa6a3c2c3322bfded749d))
* **cli:** zoom and resize the simulator window ([#6320](https://github.com/yschimke/android-simulator/issues/6320)) ([46f00e0](https://github.com/yschimke/android-simulator/commit/46f00e0f6b7c2764d05348ee3433d92e995039ad))
* configure standalone android-simulator Gradle build, CI, Renovate, and releases ([7d6d35d](https://github.com/yschimke/android-simulator/commit/7d6d35d7c9b165551e3d82926854eba44b9f9dd2))
* default watch-face previews to dwf-apk and support URL images ([#6554](https://github.com/yschimke/android-simulator/issues/6554)) ([b4aae85](https://github.com/yschimke/android-simulator/commit/b4aae8502249dd50e9debf0ed7a4f57a7b893e45))
* **dwf:** support Declarative Watch Face previews, fake complications, and simulator launch ([#6520](https://github.com/yschimke/android-simulator/issues/6520)) ([3151746](https://github.com/yschimke/android-simulator/commit/31517460e61cf2f86814d1f1d40660c23aa759d2))
* **dwf:** support real-world complication defaults, editor highlights, and clock modes ([#6573](https://github.com/yschimke/android-simulator/issues/6573)) ([aa2b428](https://github.com/yschimke/android-simulator/commit/aa2b4288bd480edfbc363201026fd8fca02a204a))
* faster simulator instrumentation runs: remembered setup, --shards, --pool ([#6708](https://github.com/yschimke/android-simulator/issues/6708)) ([0676393](https://github.com/yschimke/android-simulator/commit/06763938fb1941163ffdf17df1bebaa5d4e092a6))
* give a SurfaceView a surface in the simulator ([#6429](https://github.com/yschimke/android-simulator/issues/6429)) ([5e37017](https://github.com/yschimke/android-simulator/commit/5e37017e5445d9b961acdd94c5a8d022046ea852))
* honour @SdkSuppress in simulator instrumentation runs; fix enum InnerClasses flags; optional XR stays a phone ([#6713](https://github.com/yschimke/android-simulator/issues/6713)) ([8a8d5fd](https://github.com/yschimke/android-simulator/commit/8a8d5fd160bff22ce5261136a3e119f11fa3e797))
* load host builds of APK native libraries in compose-preview launch from a run-time index ([#6412](https://github.com/yschimke/android-simulator/issues/6412)) ([b8c134b](https://github.com/yschimke/android-simulator/commit/b8c134b1bc3a8226d255daebf51690db30545002))
* run androidTest APKs in the simulator (prototype) ([#6700](https://github.com/yschimke/android-simulator/issues/6700)) ([e8c2bcc](https://github.com/yschimke/android-simulator/commit/e8c2bccd340d0a705e0d08ed32a631edd87270b6))
* serve zstd-jni, JNA, Conscrypt and libsignal host libraries, matched by build ID ([#6415](https://github.com/yschimke/android-simulator/issues/6415)) ([cd003f3](https://github.com/yschimke/android-simulator/commit/cd003f3a394e97f415c26e4526ac57ff6fe5662c))
* simulator instrumentation runs honour the test runner's application, start at API 33, and find Google samples' tests ([#6717](https://github.com/yschimke/android-simulator/issues/6717)) ([0009b00](https://github.com/yschimke/android-simulator/commit/0009b000e6c4c0716fb416c0dcacaefeddaf6c94))
* **simulator:** add comprehensive Wear Health Services support ([#6742](https://github.com/yschimke/android-simulator/issues/6742)) ([193c232](https://github.com/yschimke/android-simulator/commit/193c232642ec87aa764f832cc98098750ef848bc))
* **simulator:** add MediaStore, CalendarProvider, Toast a11y events, appops, and test isolation ([#6754](https://github.com/yschimke/android-simulator/issues/6754)) ([be00d23](https://github.com/yschimke/android-simulator/commit/be00d23f47e7aa0e737a69ce971bdf4e6d696fe9))
* **simulator:** add modular Firebase emulator and local IPC support ([#6748](https://github.com/yschimke/android-simulator/issues/6748)) ([866d766](https://github.com/yschimke/android-simulator/commit/866d766f15a26b424bc7d1f3dd7cd3bdad0c3544))
* **simulator:** add modular GMS Auth & Identity simulation (:simulator-gms-auth) ([#6750](https://github.com/yschimke/android-simulator/issues/6750)) ([c5498d9](https://github.com/yschimke/android-simulator/commit/c5498d943c24ad24cfcccd4adb117fc068963a46))
* **simulator:** add modular GMS Location simulation (:simulator-gms-location) ([#10](https://github.com/yschimke/android-simulator/issues/10)) ([301ae54](https://github.com/yschimke/android-simulator/commit/301ae544c8c64a9a944e0d8cb3a887e979ec75b0))
* **simulator:** add modular GMS Maps simulation (:simulator-gms-maps) ([#13](https://github.com/yschimke/android-simulator/issues/13)) ([d2d381a](https://github.com/yschimke/android-simulator/commit/d2d381a16903eb6d9472033c5a1952747c3ef115))
* **simulator:** add modular Play Billing simulation (:simulator-play-billing) ([#12](https://github.com/yschimke/android-simulator/issues/12)) ([189ae84](https://github.com/yschimke/android-simulator/commit/189ae84378d293c5fc60d837967d38ced149f14e))
* **simulator:** add WatchFaceFrameCostProfiler for per-frame draw, animation churn, and ambient OPR/burn-in profiling ([#6658](https://github.com/yschimke/android-simulator/issues/6658)) ([a749697](https://github.com/yschimke/android-simulator/commit/a749697937629713cfe89078891b96b8324e76f0))
* **simulator:** build the Rive host library for macOS too ([#6759](https://github.com/yschimke/android-simulator/issues/6759)) ([c4da96a](https://github.com/yschimke/android-simulator/commit/c4da96af2099c8ec1e13d1a0f7e0b5327a69ef62))
* **simulator:** curve Wear GSB along 12 o'clock arc with cached Google Sans Flex ([#6740](https://github.com/yschimke/android-simulator/issues/6740)) ([b5d10bb](https://github.com/yschimke/android-simulator/commit/b5d10bbec7b626063fcacfcb128c9374e1ab7b42))
* simulatorDebugAndroidTest runs androidTest suites in the simulator from Gradle ([#6702](https://github.com/yschimke/android-simulator/issues/6702)) ([a66af1e](https://github.com/yschimke/android-simulator/commit/a66af1e4515f72ea17281cfdc68bb8651c090366))
* **simulator:** edge-swipe Back gesture with predictive back progress ([#6327](https://github.com/yschimke/android-simulator/issues/6327)) ([f008555](https://github.com/yschimke/android-simulator/commit/f008555be25f9b986c91e04210051c604c9f7a49))
* **simulator:** honour manifest launch modes, and test saved state through kill, recreate and savedState ([#6314](https://github.com/yschimke/android-simulator/issues/6314)) ([b57ebd7](https://github.com/yschimke/android-simulator/commit/b57ebd795f580ea3d246ff752c18d379576da385))
* **simulator:** host interactive watch faces and Wear platform services ([#6600](https://github.com/yschimke/android-simulator/issues/6600)) ([ce9efbd](https://github.com/yschimke/android-simulator/commit/ce9efbdd8f702f5ad39c2559966660aa68ed1ed9))
* **simulator:** hot-swap composable edits into the running app on reload ([#6353](https://github.com/yschimke/android-simulator/issues/6353)) ([a36ade9](https://github.com/yschimke/android-simulator/commit/a36ade937fbd80c76498543156c2c60d5f972366))
* **simulator:** integrate androidTest with AGP Gradle Managed Devices ([#6744](https://github.com/yschimke/android-simulator/issues/6744)) ([d089f5f](https://github.com/yschimke/android-simulator/commit/d089f5f30fd1199bfe057305ed6c02f14bc06e52))
* **simulator:** launch Watch Face Format APKs with cached DWF runtime ([#6531](https://github.com/yschimke/android-simulator/issues/6531)) ([2e65f96](https://github.com/yschimke/android-simulator/commit/2e65f96524ec817dab3e704ec3d2b298c6c653dc))
* **simulator:** media player and picture-in-picture on the phone ([#6331](https://github.com/yschimke/android-simulator/issues/6331)) ([935ff2b](https://github.com/yschimke/android-simulator/commit/935ff2b4f5ee88f98a4ece034504401f04c11c3a))
* **simulator:** one clipboard and one set of settings for a device's apps ([#6350](https://github.com/yschimke/android-simulator/issues/6350)) ([baa39ad](https://github.com/yschimke/android-simulator/commit/baa39adfe14d1788e76efb73ba34e34b13a29118))
* **simulator:** ordered and sticky broadcasts across a device's apps, and RECEIVER_NOT_EXPORTED ([#6347](https://github.com/yschimke/android-simulator/issues/6347)) ([2a2c34a](https://github.com/yschimke/android-simulator/commit/2a2c34ada627aa75e2c502ebed73a6eeb03727dc))
* **simulator:** phone status bar and notification shade ([#6330](https://github.com/yschimke/android-simulator/issues/6330)) ([a76cb7c](https://github.com/yschimke/android-simulator/commit/a76cb7c2df293666adcfb1f77015faee72dba288))
* **simulator:** reload {compile:false} takes classes the preview daemon already compiled ([#6356](https://github.com/yschimke/android-simulator/issues/6356)) ([3e8bd38](https://github.com/yschimke/android-simulator/commit/3e8bd389a447578a5d441dc83b8dd56710b16eb2))
* **simulator:** return an activity's result to the device's app that started it ([#6345](https://github.com/yschimke/android-simulator/issues/6345)) ([10cf8be](https://github.com/yschimke/android-simulator/commit/10cf8be4c253b4b97ae6efb0dda163981b71feb3))
* **simulator:** Rive's Compose API renders on the host's EGL ([#16](https://github.com/yschimke/android-simulator/issues/16)) ([0883324](https://github.com/yschimke/android-simulator/commit/08833243fc0f2b825dfd1b27a15a24c90ce08e67))
* **simulator:** run a release APK's R8-rewritten Guava from its own copy ([#19](https://github.com/yschimke/android-simulator/issues/19)) ([5bccc83](https://github.com/yschimke/android-simulator/commit/5bccc8335c960eb8c3418fa880610a5857e3c3bb))
* **simulator:** run Rive apps, with a host librive-android and TextureView surfaces ([#6753](https://github.com/yschimke/android-simulator/issues/6753)) ([5bb0ce7](https://github.com/yschimke/android-simulator/commit/5bb0ce73939b22ed32235b5e87adfc44360feefe))
* **simulator:** screenshot a split screen whole, both apps' halves in their places ([#6346](https://github.com/yschimke/android-simulator/issues/6346)) ([ee45649](https://github.com/yschimke/android-simulator/commit/ee456499b5d18d94bfe23d3b770b8266c40f05a6))
* **simulator:** share broadcasts, content providers and /sdcard between a device's apps ([#6343](https://github.com/yschimke/android-simulator/issues/6343)) ([05b9710](https://github.com/yschimke/android-simulator/commit/05b9710389dfd1f8f5539768618011e6432989a3))
* **simulator:** show the device's other apps with their own launcher icons ([#6344](https://github.com/yschimke/android-simulator/issues/6344)) ([8439120](https://github.com/yschimke/android-simulator/commit/843912089bf07e233c74cf341ce23441f8f4a573))
* **simulator:** split screen between two of a device's apps, along a foldable's fold ([#6340](https://github.com/yschimke/android-simulator/issues/6340)) ([02d4a0f](https://github.com/yschimke/android-simulator/commit/02d4a0f96791a207e63eeb62b943799b2bf220df))
* **simulator:** stage Robolectric in the distribution as lib-robolectric ([#20](https://github.com/yschimke/android-simulator/issues/20)) ([a9d4c9c](https://github.com/yschimke/android-simulator/commit/a9d4c9c228b7a47b1a536e3e07840ef3c6d4ff45))
* **simulator:** start, stop and bind another of the device's apps' services ([#6349](https://github.com/yschimke/android-simulator/issues/6349)) ([62bd04f](https://github.com/yschimke/android-simulator/commit/62bd04fd2674c55a1413b50defa066b3be3f310d))
* **simulator:** support Wear watch face, Watch Face Push and complication scenarios ([#6544](https://github.com/yschimke/android-simulator/issues/6544)) ([004d9b6](https://github.com/yschimke/android-simulator/commit/004d9b6c8aba38037a9156b9c72ed3f90d79288e))
* **simulator:** switch the device's screen between its apps (home screen, startActivity, foreground) ([#6338](https://github.com/yschimke/android-simulator/issues/6338)) ([42f97f5](https://github.com/yschimke/android-simulator/commit/42f97f535fea45cb75cd5b11054e4f26cf570ff3))
* **simulator:** write to another app's provider files, its change notifications and URI grants ([#6348](https://github.com/yschimke/android-simulator/issues/6348)) ([f23afb0](https://github.com/yschimke/android-simulator/commit/f23afb07a89c377034d257dad88eb6a827b5ff28))
* UiAutomator and PixelCopy in simulator instrumentation runs; the simulated clock keeps up with real time ([#6710](https://github.com/yschimke/android-simulator/issues/6710)) ([cc0ba89](https://github.com/yschimke/android-simulator/commit/cc0ba89cb269701c0640a4928786768f00394b0c))


### Bug Fixes

* **ci:** bootstrap depot_tools in build-angle.sh and tune renovate rules ([#6464](https://github.com/yschimke/android-simulator/issues/6464)) ([b87f29d](https://github.com/yschimke/android-simulator/commit/b87f29dcb8bf8d0c4aa219c1133aee6d8878eeab))
* **ci:** install MetalToolchain in build-angle.sh when missing ([#6481](https://github.com/yschimke/android-simulator/issues/6481)) ([fdc703c](https://github.com/yschimke/android-simulator/commit/fdc703c795d27350d0b1ccfb455545d0bca9fd24))
* **cli:** Android Studio's Device Settings, Rotate and volume buttons on --adb ([#6333](https://github.com/yschimke/android-simulator/issues/6333)) ([17c3d5b](https://github.com/yschimke/android-simulator/commit/17c3d5b53f9eea7c209e6ae19b8fae49c595b427))
* **cli:** apply associate()'s device filters to the simulator's Bluetooth candidates ([#6304](https://github.com/yschimke/android-simulator/issues/6304)) ([0386632](https://github.com/yschimke/android-simulator/commit/0386632d9cff43d5f325b4edfafa2361f2365cc2))
* **cli:** ask about XR tracking and local-network permissions instead of granting them at install ([#6309](https://github.com/yschimke/android-simulator/issues/6309)) ([32d4ac0](https://github.com/yschimke/android-simulator/commit/32d4ac0b2253336297c8676965cf8907f50535e3))
* **cli:** Bluetooth off when launched in airplane mode; GATT notify only to subscribers ([#6289](https://github.com/yschimke/android-simulator/issues/6289)) ([f1c390b](https://github.com/yschimke/android-simulator/commit/f1c390b8745e840d7753380446f2092e807ee1eb))
* **cli:** boot launch --adb app.apk once, on the app ([#6335](https://github.com/yschimke/android-simulator/issues/6335)) ([d4faf3b](https://github.com/yschimke/android-simulator/commit/d4faf3b4afceaef2db68de7fc4ed7a60b05e4c4a))
* **cli:** build providers through the app's factory and connect binds by component ([#6258](https://github.com/yschimke/android-simulator/issues/6258)) ([b447623](https://github.com/yschimke/android-simulator/commit/b447623c45226a465e26184e2bda7a9897e2d031))
* **cli:** deliver permission results to the requester and start with Bluetooth on ([#6263](https://github.com/yschimke/android-simulator/issues/6263)) ([4abc121](https://github.com/yschimke/android-simulator/commit/4abc121cc31d20ff10e0acb52af5d8ef55ba0da4))
* **cli:** deliver wrist tilt before waking ([#6291](https://github.com/yschimke/android-simulator/issues/6291)) ([05b30d1](https://github.com/yschimke/android-simulator/commit/05b30d1fcb4296c7ffa6b80d6e6735cc76e265d8))
* **cli:** draw Wear Widgets as their host containers, without a card ([#6284](https://github.com/yschimke/android-simulator/issues/6284)) ([cb04b00](https://github.com/yschimke/android-simulator/commit/cb04b00ddcfb8dff4875c64f201d18464b9c191d))
* **cli:** follow the log for adb logcat and Android Studio's Logcat window ([#6334](https://github.com/yschimke/android-simulator/issues/6334)) ([07bc1f5](https://github.com/yschimke/android-simulator/commit/07bc1f50767281fd9db72dddc4fa37406de088f6))
* **cli:** grant permission requests and walk real views inside Compose hierarchies ([#6262](https://github.com/yschimke/android-simulator/issues/6262)) ([303eb33](https://github.com/yschimke/android-simulator/commit/303eb339b27e38ae20483e63e88616190f154b35))
* **cli:** Horologist's app helper flows in the paired simulator ([#6292](https://github.com/yschimke/android-simulator/issues/6292)) ([69eb20c](https://github.com/yschimke/android-simulator/commit/69eb20c253a97f42b25d85e09ae7dbe445029d4c))
* **cli:** keep macOS's look and feel out of the simulator sandbox ([#6317](https://github.com/yschimke/android-simulator/issues/6317)) ([3b00916](https://github.com/yschimke/android-simulator/commit/3b00916059af193d55bc5235cf42e55bedd4d43f))
* **cli:** keep the simulated storage root and tree paths safe, and keep picker requests answerable ([#6323](https://github.com/yschimke/android-simulator/issues/6323)) ([7147f8d](https://github.com/yschimke/android-simulator/commit/7147f8d92c30766481d2222472b37c9d6071e86e))
* **cli:** keep the simulator's picture when its window shrinks, and let it go behind other windows ([#6328](https://github.com/yschimke/android-simulator/issues/6328)) ([f14d458](https://github.com/yschimke/android-simulator/commit/f14d458d64359c91f7c6fa6e1ef546362fa96c33))
* **cli:** launch alias launchers and factory-built components in the simulator ([#6254](https://github.com/yschimke/android-simulator/issues/6254)) ([05716f9](https://github.com/yschimke/android-simulator/commit/05716f93daf2d3bed831c6cb5362a8de6719afc1))
* **cli:** make the launch --adb device work beside an emulator and in Android Studio ([#6325](https://github.com/yschimke/android-simulator/issues/6325)) ([79d4adc](https://github.com/yschimke/android-simulator/commit/79d4adc16c616537f8ab4c28486e806d77055644))
* **cli:** run real apps in the launch simulator ([#6251](https://github.com/yschimke/android-simulator/issues/6251)) ([7182059](https://github.com/yschimke/android-simulator/commit/7182059c54ad5f47bfca060a515f7ea67471bff2))
* **cli:** simulator activities launch on the caller's display ([#6276](https://github.com/yschimke/android-simulator/issues/6276)) ([a0a46a5](https://github.com/yschimke/android-simulator/commit/a0a46a55d726412fdc657fe8a555ceba81bba074))
* **cli:** simulator home screen faults found on Home Assistant and Cadence ([#6287](https://github.com/yschimke/android-simulator/issues/6287)) ([8ca09f4](https://github.com/yschimke/android-simulator/commit/8ca09f46108a3e2e668017cad0410037c30b4b32))
* **cli:** start the simulator window fitted with room to spare, and keep it on screen ([#6324](https://github.com/yschimke/android-simulator/issues/6324)) ([7e8bede](https://github.com/yschimke/android-simulator/commit/7e8bede7ea6e57cb741e34f7ba7f3556d90a1408))
* **cli:** use .tar.gz for distTar and prefer lib-robolectric/ over lib-daemon-android/ ([#25](https://github.com/yschimke/android-simulator/issues/25)) ([81e8333](https://github.com/yschimke/android-simulator/commit/81e833354151134444af40dfa3173ca0fe8750d7))
* **cli:** Wear remote interactions and Horologist work across the paired simulator ([#6283](https://github.com/yschimke/android-simulator/issues/6283)) ([a822304](https://github.com/yschimke/android-simulator/commit/a822304940e393f9c52a8dee018a95f8d771963b))
* composite SurfaceView frames through the view's full transform ([#6430](https://github.com/yschimke/android-simulator/issues/6430)) ([3f61190](https://github.com/yschimke/android-simulator/commit/3f61190388b56016058f2a080660495b83bfc6cc))
* **deps:** update dependency androidx.test:monitor to v1.8.0 ([#6408](https://github.com/yschimke/android-simulator/issues/6408)) ([d63b779](https://github.com/yschimke/android-simulator/commit/d63b779791baeb4e43f344174884464bdd1f0910))
* **deps:** update dependency org.robolectric:android-all to v17 ([#6409](https://github.com/yschimke/android-simulator/issues/6409)) ([cd7d4d8](https://github.com/yschimke/android-simulator/commit/cd7d4d82d9f9cac5072c0f233e41c78cd2af1725))
* **deps:** update dependency org.robolectric:android-all to v17-robolectric-16653203 ([#6475](https://github.com/yschimke/android-simulator/issues/6475)) ([6460578](https://github.com/yschimke/android-simulator/commit/646057883dd064fbc2c96bc1ebfe25af8f22375c))
* **deps:** update ktfmt to v0.28.0 ([#6480](https://github.com/yschimke/android-simulator/issues/6480)) ([14a657a](https://github.com/yschimke/android-simulator/commit/14a657a0f1fa1931e813547b93b3e1ffbbce5a13))
* **deps:** update robolectric to v4.18.1 ([#6707](https://github.com/yschimke/android-simulator/issues/6707)) ([7b51eb1](https://github.com/yschimke/android-simulator/commit/7b51eb1f135a5b3b720e4d241365d24f6646a681))
* **dwf-apk:** ambient command no longer toggles; failed faces fail; wait for first frame ([#6623](https://github.com/yschimke/android-simulator/issues/6623)) ([e516f32](https://github.com/yschimke/android-simulator/commit/e516f328a040180c622b2fdac8e779c1ca4ea684))
* **dwf-apk:** bridge requests name their whole state and wait for their frame ([#6642](https://github.com/yschimke/android-simulator/issues/6642)) ([5acd910](https://github.com/yschimke/android-simulator/commit/5acd910878a932f07995aa85785b9098b8b50291))
* **dwf-apk:** create runtime instances one at a time and keep the runtime's services bound ([#6641](https://github.com/yschimke/android-simulator/issues/6641)) ([16b9bbc](https://github.com/yschimke/android-simulator/commit/16b9bbcf855223a021955da6093b472b90085acd))
* **dwf-apk:** draw the runtime's render-node layers onto software canvases ([#6620](https://github.com/yschimke/android-simulator/issues/6620)) ([64142df](https://github.com/yschimke/android-simulator/commit/64142df5db9758e0f9640397c29b4cbbf9b8c07f))
* **dwf-apk:** fail the render instead of serving the simulator's built-in face ([#6604](https://github.com/yschimke/android-simulator/issues/6604)) ([c837fc6](https://github.com/yschimke/android-simulator/commit/c837fc6ffdad4027a733872a8f7b150e21acb20d))
* **dwf-apk:** release an instance the runtime hands back after its client was released ([#6640](https://github.com/yschimke/android-simulator/issues/6640)) ([34032b2](https://github.com/yschimke/android-simulator/commit/34032b25ac28d2afe142865b3514597978019ebb))
* **dwf-apk:** release the live frame reader when attaching fails ([#6631](https://github.com/yschimke/android-simulator/issues/6631)) ([efcd8a2](https://github.com/yschimke/android-simulator/commit/efcd8a25b0e69393ec43088135e15fae11264429))
* **dwf-apk:** take frames from the live engine draw so the date is the real (or pinned) one ([#6628](https://github.com/yschimke/android-simulator/issues/6628)) ([d3730ec](https://github.com/yschimke/android-simulator/commit/d3730ecb0d667a71d0997e65cbe061dbe4095ccf))
* **dwf-apk:** wait for the wallpaper engine so a pushed face gets live frames ([#6635](https://github.com/yschimke/android-simulator/issues/6635)) ([ad51609](https://github.com/yschimke/android-simulator/commit/ad51609be2a9bfce8eafe057452f95d56bcde403))
* fix DWF ColorConfiguration tinting and NamedVariable registration ([#6563](https://github.com/yschimke/android-simulator/issues/6563)) ([d6c34dd](https://github.com/yschimke/android-simulator/commit/d6c34ddad57768290efc79fc7fb0033161b7e4ff))
* keep the simulator control channel JSON only when native code prints ([#6443](https://github.com/yschimke/android-simulator/issues/6443)) ([920cdac](https://github.com/yschimke/android-simulator/commit/920cdac5865e21b3a815088c302eaf5306c51e44))
* load JNA and graphics-path in the simulator, with a sample app exercising every host native ([#6422](https://github.com/yschimke/android-simulator/issues/6422)) ([fc18433](https://github.com/yschimke/android-simulator/commit/fc184339f50af0d5609672b002cf5f66552e173e))
* refetch the host-natives index after an hour, not a day ([#6445](https://github.com/yschimke/android-simulator/issues/6445)) ([03b7ba1](https://github.com/yschimke/android-simulator/commit/03b7ba12219af50ff930194226a55767493238fd))
* refresh stale resource previews and honor AndroidX-shaped projects ([#6402](https://github.com/yschimke/android-simulator/issues/6402)) ([ba817da](https://github.com/yschimke/android-simulator/commit/ba817dad6960bff95d1f74d618229c6f2ae5cc2e))
* render Filament's sRGB swap chains in the simulator ([#6436](https://github.com/yschimke/android-simulator/issues/6436)) ([d53a3f2](https://github.com/yschimke/android-simulator/commit/d53a3f2e9eb8f91a3e93d4f579fd49afb42a38c2))
* report a startup native-library failure on the control channel ([#6427](https://github.com/yschimke/android-simulator/issues/6427)) ([dd15f53](https://github.com/yschimke/android-simulator/commit/dd15f53dfe7b3775307bb80e4e7b21ed52490937))
* send filament-jni's native log to logcat, not the control channel ([#6438](https://github.com/yschimke/android-simulator/issues/6438)) ([4f6a7f7](https://github.com/yschimke/android-simulator/commit/4f6a7f70dea1c4ff410ec738c6d9e33e1bb2bc3e))
* **simulator-gms-location:** support 21.x LocationAvailability ctor and geofence DWELL transitions ([#17](https://github.com/yschimke/android-simulator/issues/17)) ([7b7416e](https://github.com/yschimke/android-simulator/commit/7b7416e536a1c0f4daaceb79376a945e9bc1fe4e))
* **simulator-play-billing:** register billing before app startup and avoid duplicate purchase broadcast ([#22](https://github.com/yschimke/android-simulator/issues/22)) ([50324cd](https://github.com/yschimke/android-simulator/commit/50324cd587f5069cfd0e2c2dd11faea7149618ca))
* **simulator:** a split screen's screenshot shows the other app's half black while its screen is off ([#6351](https://github.com/yschimke/android-simulator/issues/6351)) ([93670f7](https://github.com/yschimke/android-simulator/commit/93670f7657cd3c493fe691f4eca16d2c32ea1a6b))
* **simulator:** address Codex review findings for GMS Auth ([#6750](https://github.com/yschimke/android-simulator/issues/6750)) ([#6752](https://github.com/yschimke/android-simulator/issues/6752)) ([c109018](https://github.com/yschimke/android-simulator/commit/c10901861828338abd61a2333b03bc99238e4e39))
* **simulator:** answer a restarting reload or restart once the screen is still ([#6371](https://github.com/yschimke/android-simulator/issues/6371)) ([655466f](https://github.com/yschimke/android-simulator/commit/655466f56f214a96d776677ef83683c782e661e4))
* **simulator:** default weatherLastUpdated to empty so icuText formats clock time ([#6587](https://github.com/yschimke/android-simulator/issues/6587)) ([6a52059](https://github.com/yschimke/android-simulator/commit/6a52059626714021f002691b556ff966ada479ba))
* **simulator:** Filament on macOS no longer crashes waiting on an EGL fence ([#15](https://github.com/yschimke/android-simulator/issues/15)) ([86c7e63](https://github.com/yschimke/android-simulator/commit/86c7e636087a8d6d6fdd62e3769f223893f316e5))
* **simulator:** harden CLI/ADB concurrency, host lifecycle, platform emulation, and Wear state ([#6663](https://github.com/yschimke/android-simulator/issues/6663)) ([e5d34b9](https://github.com/yschimke/android-simulator/commit/e5d34b96f9078e2f15570a39b6db281716bd94eb))
* **simulator:** harden MediaStoreProvider selection/filenames and resolve CalendarContract.Instances ([#6755](https://github.com/yschimke/android-simulator/issues/6755)) ([8e2b8d5](https://github.com/yschimke/android-simulator/commit/8e2b8d50fd473c75defa9468da41fd16c93e5711))
* **simulator:** join calendar visibility into instances and split AND selection clauses quote-awarely ([#6756](https://github.com/yschimke/android-simulator/issues/6756)) ([94835fe](https://github.com/yschimke/android-simulator/commit/94835fe0b802bd743221886e0e3f07b943ef464e))
* **simulator:** map WFF DefaultProviderPolicy slot order to runtime wire slot IDs ([#6591](https://github.com/yschimke/android-simulator/issues/6591)) ([21d1d3d](https://github.com/yschimke/android-simulator/commit/21d1d3dd26a1007cbf5efd832aaefcd09f6c8e7a))
* **simulator:** measure live-frame allocations on the main drawing thread ([#6660](https://github.com/yschimke/android-simulator/issues/6660)) ([c151448](https://github.com/yschimke/android-simulator/commit/c151448db27e09299ff75e686e1c02f38ee8800a))
* **simulator:** preserve Skiko native provisioning in ApkDwfCompilerMain ([#6763](https://github.com/yschimke/android-simulator/issues/6763)) ([67a30a0](https://github.com/yschimke/android-simulator/commit/67a30a01e741cbba138256a33d93f703760488f5))
* **simulator:** resolve APK converter and instrumentation runner bugs ([#6745](https://github.com/yschimke/android-simulator/issues/6745)) ([4492ea0](https://github.com/yschimke/android-simulator/commit/4492ea0b3e98da8c2dafdcb74a6eb5c05e4d8c54))
* **simulator:** retarget R8 super calls to indirect superinterface defaults ([#6758](https://github.com/yschimke/android-simulator/issues/6758)) ([b69de7b](https://github.com/yschimke/android-simulator/commit/b69de7b192364ffe56932b72dd2619ccdbf7d393))
* **simulator:** Rive host build on glibc 2.28, and its Compose API fails cleanly ([#6760](https://github.com/yschimke/android-simulator/issues/6760)) ([880241b](https://github.com/yschimke/android-simulator/commit/880241b7719b6cfc7bc3a1086a4743fbc9af39b4))
* **simulator:** route Back through OnBackInvokedCallback for opted-in windows ([#6303](https://github.com/yschimke/android-simulator/issues/6303)) ([9d80850](https://github.com/yschimke/android-simulator/commit/9d8085017be5e425a48c95f34cce107cfb40436d))
* **simulator:** shadow DisplayOffloadManager and DisplayControlLock stubs ([#6597](https://github.com/yschimke/android-simulator/issues/6597)) ([0ca7abf](https://github.com/yschimke/android-simulator/commit/0ca7abfe62ac08c7bfc01a58e7691c257113e913))
* **simulator:** shadow Wear SDK haptics ([#6357](https://github.com/yschimke/android-simulator/issues/6357)) ([9460a3c](https://github.com/yschimke/android-simulator/commit/9460a3c88e0268503c7e16bd8c7a00d8f501cb8d))
* **simulator:** wire regional FirebaseFunctions clients to configured emulator ([#11](https://github.com/yschimke/android-simulator/issues/11)) ([70e54fc](https://github.com/yschimke/android-simulator/commit/70e54fc017155eb8fa5c25b498dad8d7fb3ac42f))
* **simulator:** wire scene DefaultProviderPolicy defaults into WatchFaceClient ([#6576](https://github.com/yschimke/android-simulator/issues/6576)) ([794c447](https://github.com/yschimke/android-simulator/commit/794c447f805b02fcaf5588a8dc70b286942f0185))
* **watchface:** clear stale slots before flavor config and refresh flavor complications ([#6559](https://github.com/yschimke/android-simulator/issues/6559)) ([079411e](https://github.com/yschimke/android-simulator/commit/079411e609871c38c96fd090c22d1b9e95ca1b65))
* **watchface:** support flavor config on APK host and reset complication colors ([#6557](https://github.com/yschimke/android-simulator/issues/6557)) ([231f880](https://github.com/yschimke/android-simulator/commit/231f8808facd32ce4281e7e0fba9607d8b488f0d))


### Performance Improvements

* **cli:** cut the simulator's memory: stream APK conversion, cap heaps, collect idle graphics ([#6296](https://github.com/yschimke/android-simulator/issues/6296)) ([c200fc8](https://github.com/yschimke/android-simulator/commit/c200fc8be44c86a8a256ec7348db897763a0c697))
* **cli:** reconvert only the classes a rebuilt APK changed, and prune the conversion cache ([#6297](https://github.com/yschimke/android-simulator/issues/6297)) ([bf13e5e](https://github.com/yschimke/android-simulator/commit/bf13e5ea98f019941817b0c9f7c5966e330d97eb))
* update the screen for a SurfaceView frame without redrawing its window ([#6433](https://github.com/yschimke/android-simulator/issues/6433)) ([b3b23f3](https://github.com/yschimke/android-simulator/commit/b3b23f3237b6e9932fdace3a6b14576dfe5e1f5c))
