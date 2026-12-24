package cz.garon.pulselane.core

import java.security.MessageDigest
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

/**
 * Tripwire (task 1.11): the charts of fixed synthetic inputs are frozen per generator and analysis
 * version. Saved charts, scoring rules and records are keyed by those versions, so whatever changes the written
 * charts, intended or not, has to come with a new ChartGenerator.ALGORITHM_VERSION (or AudioAnalyzer.ANALYSIS_VERSION
 * for analysis changes). The failure message prints the entry to paste after such a deliberate change.
 */
class GoldenChartsTest {
    private val golden = mapOf<String, Map<String, String>>(
        // Mapper v27: a small network hears where somebody sings and where syllables start (VocalNet, Singing); a note rather falls on
        // a syllable than on a held one, and a song nobody sings in keeps the maps of v26. Release L (0.31.0-dev) froze mapper
        // sung-phrases-v27 with analysis onset-analysis-v31-singing: never rewrite these entries; a change of output needs a new
        // mapper or analysis version.
        "sung-phrases-v27 / onset-analysis-v31-singing" to mapOf(
            "steady/easy" to "a5ba37bdb59daf79b2f54c4a295123ad829bc5f5e3301192e5e3cb84c1c85c5e",
            "steady/normal" to "c41b887520c9694bcad6074a304756aa070b2009445199f5292da4e76a39857f",
            "steady/hard" to "c2c8a1db8b239e1c08ba6f58e6ee9fd6543267bed9328e25a7d07bb02c7aa933",
            "steady/extreme" to "ce2db29a3c455ee21c3d231e51f8ec1b282127641833861b3bb9af98a439ada4",
            "sung/easy" to "4bf8ff5d17b4d61d1ad0fcf31f7af9c065c400542da83365a28864ca8f2ea036",
            "sung/normal" to "3f25600c2ca55307e4402710d89cd4be49497e7a79251d0add4829c8b3e536b0",
            "sung/hard" to "c2c8a1db8b239e1c08ba6f58e6ee9fd6543267bed9328e25a7d07bb02c7aa933",
            "sung/extreme" to "4302ac8597887926bc2a982bfcd54cce34fec5cafc946183ae8599881ea08b97",
            "sparse/easy" to "e516160f306e7b42b57b085f37abb2db6a63558e0529c6d89f0b63a70e9c2a77",
            "sparse/normal" to "b8274e1f7dcb28c7b29ff923d2c1013d5fadd124c7f646c00704473687d50045",
            "sparse/hard" to "590751046ffcffcdfb55b21e2ffe462b6345c6fe2e207a7bb9ebf8db00a80405",
            "sparse/extreme" to "c194cb98dcbbc91a6fcdd128e4fd7a1db7ea532f5e035febf6182b45a87219ab",
            "band/easy" to "e03b0e976bc924d7861351d9c8b6aa1a2cb25863ef99dc8b429ee65584cec0b9",
            "band/normal" to "47987ba2cff26de6a6161f26dc6357113c6bb32feb39fb3526bfae5dba987cc9",
            "band/hard" to "4a5077b29f361d857b5c46a6411e4e6860cdcef0a3e9e350a11dc2e0fe6555fe",
            "band/extreme" to "555687019595a74998fb005bf0aed29c62dd8a566fc3cb529996117d9d4497a2",
        ),
        // Mapper v26: Extreme takes bass and melody support of both layers in a phrase in the busier half of the song. Release H
        // (0.27.0-dev) froze mapper mixed-support-v26 with analysis onset-analysis-v30-hits-under-tones: never rewrite these
        // entries; a change of output needs a new mapper or analysis version.
        "mixed-support-v26 / onset-analysis-v30-hits-under-tones" to mapOf(
            "steady/easy" to "e365ce008b88377041a6cce69f5ddbbea926bd239deb1c57cb540acadbd3b70a",
            "steady/normal" to "8a0d343ec05f20b68ced4581a8b18c1e1dc172c413c2bb184c315c74471e28c2",
            "steady/hard" to "7fe86fc2ed401547072654da2471c96a6e62e506708dd4af9eb62f0e46927c98",
            "steady/extreme" to "f92fed2b4d051a63f63ca270306fb7a53b3a01f728da9201a090a63a958f1658",
            "sparse/easy" to "165b60e00aa62007daf63bbd4f09b56f2bd3431a546fae146f678dfb5fc2a0cd",
            "sparse/normal" to "c4e966f125ce07716736201db8f3be94fea6100e6d2faeb2ed8f8d8a7fb29294",
            "sparse/hard" to "726e68dcd5cdc5e49c97daef9cce2aed795234c2810a0a20588428687618c439",
            "sparse/extreme" to "a3430a87862dd80def63addc685c7814956adbcc294aadbcf5960a06b4f01e2b",
            "band/easy" to "3c0e9b975286aaa8c1353adce82f7743e4e46a14e6080ba0e26737b7798ce62a",
            "band/normal" to "9ae99d45d4c7ae9dda210cc844f15997bac3a80a6042569a4f7f8e7d3cd74f2c",
            "band/hard" to "efa999d0d4723086ac2447e95b82cc0156b98d8d0a3611e810f289423c92d272",
            "band/extreme" to "530552b2b4680446323305802b90cbef14cd254464583434729339e7c3721124",
        ),
        // Mapper v25: a run of half beats is a rhythmic figure at any tempo (LocalRhythm), Hard and Extreme take bass and melody
        // support up to 4.4 notes per second; the analysis dates every primary onset alike (v27), keeps the time of an onset
        // without an audible entry (v28), dates a longer rise at a smaller share of its power (v29) and keeps a hit under a
        // sounding tone apart from the tone's entry (v30). Release G (0.26.0-dev) froze mapper tempo-figures-v25 with analysis
        // onset-analysis-v30-hits-under-tones: never rewrite these entries; a change of output needs a new mapper or analysis version.
        "tempo-figures-v25 / onset-analysis-v30-hits-under-tones" to mapOf(
            "steady/easy" to "ba14735039d336fd596681140350d52578d4c3d819a066991b3d2cdbccecb2b0",
            "steady/normal" to "af38a4570cbfcf9a3d9b4482f5f526e2092fac0ecc0f3bacbec969788246c985",
            "steady/hard" to "31fe2a272dc5cf61c94198ffea1c46697a4ebedee801293c4787d8d143d9d5c0",
            "steady/extreme" to "4c4294df4dcbcaf9bd41a774551ddbe3463c04acc3ae3d226199038385eec3e6",
            "sparse/easy" to "7dd0574cca1fbc27e7cb00dfddf411e76f913cd66cd9eaf7a3650684fdf8f4b9",
            "sparse/normal" to "a98cd578a343018d967b3978318e099410e196919df3363b50cc478d408a98a1",
            "sparse/hard" to "56ed5d327df858731a49cb2d879b139ecd9d088c5ca155603092bd9d0a61748b",
            "sparse/extreme" to "2a396d785d9fa73909b0b952bae03b5e6d92cbcf71884f8133a190f77f2c3654",
            "band/easy" to "b08d6d5f227bf1d74ffe5c700eb98893d5f93372e106065f803c84fdb61dae3a",
            "band/normal" to "4a649ff6e636f5836a9396f3911e1ffe41bc96a283612419b4b750c6c716575d",
            "band/hard" to "4c6e30d912d153771bfa18e626e71b24f2134a140de971b664b413c052a170eb",
            "band/extreme" to "a4895b4081b2ed83c061ed9ab411469b572c126358faf079efd964bbf04f5608",
        ),
        // Mapper v24: bass and melody fill only inside the main music, the analysis scales its bass and melody constants with
        // the song's level (task 4.4), the first stage's drive cap is 0.8 (task 5.4 target), and notes added after the
        // selection are aligned too (task 4.7). Release F (0.25.0-dev) froze mapper fill-span-v24 with analysis
        // onset-analysis-v26-track-level: never rewrite these entries; a change of output needs a new mapper or analysis version.
        "fill-span-v24 / onset-analysis-v26-track-level" to mapOf(
            "steady/easy" to "1b4acd1a0f61ab46b7417ad55240726e250ecea54a5f4cbb47ed2a64458d66cf",
            "steady/normal" to "943f8bfd918aed42ac0da06a8035bfdf461b176e0347b8dc0de03b172c249265",
            "steady/hard" to "7caa3a9d2fe6cab5d9d90f26004903822ce31dbb2f8da0c651cb0a89ea07eff6",
            "steady/extreme" to "9dabb10c88fb45c3a3a405d2dcad22b499d6701ebc88c8e2bf8e8b8b71bee0c4",
            "sparse/easy" to "ddf355a9974b2dae57cd0796bb8857161201425f0ed8d19e225b63c97f3c583c",
            "sparse/normal" to "32434cd615941a2fd1f02202de00d5033a9739535fa0f8dc8f1e983e4d18d8f5",
            "sparse/hard" to "ac06136a49e2d0a953e51ff760079e0d1f1b96b9ef789c112a56cbbb7fcfd3fc",
            "sparse/extreme" to "c7ee1d2e47b963f29d45523fdee3aa40b96c1fbf85a15f451d28c66bd9693a6e",
            "band/easy" to "b5ab771856fcb329a2d1206c7d1dd12a424112ea3f363e51e468d7cccaa08277",
            "band/normal" to "c80d86cf58b0c98ab4fd2a17b0036fade3ce686a267b6e416a0de4415d750a86",
            "band/hard" to "3b97c3c96acb720c34696b73cd2281473124a6090092b903f90f4d6730af44f5",
            "band/extreme" to "bdd69616fadfe03e0e7d6b4cc1e059229506833a01862e30ca8c595409e5683e",
        ),
        // Mapper v23 (phase 7): every level keeps the note times of the one below (task 7.1), its pool is the metric layers of
        // the music, Extreme's room for ornaments closes with the intensity, and the phrase cap follows the stage targets
        // (task 7.2). Release E (0.24.0-dev) froze mapper metric-levels-v23 with analysis onset-analysis-v25-tone-decay: never
        // rewrite these entries; a change of output needs a new mapper or analysis version.
        "metric-levels-v23 / onset-analysis-v25-tone-decay" to mapOf(
            "steady/easy" to "6cf66b6d7784adf6084b5d3483ddf24160fd37bbb6b8bcad7c13ec110bdc41c4",
            "steady/normal" to "e6cbbb213b2912420ff54e154348fd9d49cc8f72ae6c3376717cb8d9c8451e48",
            "steady/hard" to "163765855d832f7c69c8ac54c61e368d859ec357cff85a63b7611e5544ad5d37",
            "steady/extreme" to "34c4a04957fb264e5b5c7fcbd3f7415fb5d6e277d27441bda11242fc240acb3c",
            "sparse/easy" to "ee0697c318118913b80a68dc03c1f199375b6491267ca1476998ada82a7dc446",
            "sparse/normal" to "f44a4d13dca4ff74b574d66e8a330f615054fa92af275e6c3579104d264e4004",
            "sparse/hard" to "a5b7282f9e287ccd3e57fb25e674e9688ca8d692bd23cda4200cb2d8c6b98d83",
            "sparse/extreme" to "4e8b090c41741e3378cd39da47f79d2ec37d9780e51c2b1980ef8eb084a98f4b",
            "band/easy" to "1df30a8c0e3b602e06f920e7ef1434b7dbac3dda76720af782ffb21f88d38e1b",
            "band/normal" to "bda611d083f60ee44cd2cc89d99c7e955488179b41dc5e54ae4815081afe9257",
            "band/hard" to "22038c8552ef0fed7b0b1f0aa1569bf13a9cc52a96f637efa9ff5ae1e9c862d0",
            "band/extreme" to "28b80903574ed474303938c83787f2e164959cf1ec8fdbdc5a0c808d055c76df",
        ),
        // Mapper v22 (phase 6): holds on held tones, swipes and double hits where the music asks for them, lanes from the
        // music planned with the thumbs. Release D (0.23.0-dev) froze mapper music-lanes-v22 with analysis
        // onset-analysis-v25-tone-decay: never rewrite these entries; a change of output needs a new mapper or analysis version.
        "music-lanes-v22 / onset-analysis-v25-tone-decay" to mapOf(
            "steady/easy" to "89026ca20b668662e2c8a7731e0ccc5504fef123bdc7175603149beb6ce3d769",
            "steady/normal" to "986e531c64fbc9b7df539dc7f3965961a91f98b0085eaaaa624fe216a30b1f59",
            "steady/hard" to "10606293588a3d06dbe3c97c913bf2dc631579eb256615ac45e5de7a9f32bcde",
            "steady/extreme" to "5816d9a4c3ab3bf163b5b9faea33aec6df0e983c127e30e13290a6a8f9d75c84",
            "sparse/easy" to "2ab180cb859c6b994db4464604ce8a9cb5b3cf84cd8582691a90f034253097d4",
            "sparse/normal" to "de7012ab47e3f0d672c48b74cd11f4701a6d0a399970b87ecc68ad4a1ca975a9",
            "sparse/hard" to "fceb24b17ba6be1f39329ab579c8da61b2362349190b517c588357b927d336e5",
            "sparse/extreme" to "cc54103ee0a8a795f4cc1a56740268ee4c3fc981fc0c436b6b8ac0fd3c84a030",
            "band/easy" to "75c7e4a965630b9ebcc2241331ebfa772b2b89a3da580a2906b82d7a57689930",
            "band/normal" to "43e10da310c99d0e93a48e13b9a9b3440a4bdedddf5217b91d4f26b302f40b57",
            "band/hard" to "a8ab3c306cc5541fd50008c575660a36b3860b82b94a5abfccf29d5f6a154628",
            "band/extreme" to "6a6d3e5c18c24554bf45421f40299fb8f6c33ceebbf8a6a151498298751eb94a",
        ),
        // Mapper v21 (tasks 5.2-5.4): stage boundaries on the song's parts, repeated parts play the notes of the first
        // with one escalation step more each time, density driven by the music's intensity, rests at the ends of phrases.
        // Release C (0.22.0-dev) froze mapper part-stages-v21 with analysis onset-analysis-v22-song-parts: never
        // rewrite these entries; a change of output needs a new mapper or analysis version.
        "part-stages-v21 / onset-analysis-v22-song-parts" to mapOf(
            "steady/easy" to "911f837bfb5f7c05105c7653c95fdc9615895baedd11bd4c3256ea7679c06b96",
            "steady/normal" to "8cdea8234cad858c5681757f41ea3fc0851f58117bc3debb9e3b4db99698b014",
            "steady/hard" to "ba5ba6f37d1dbbad29e7eede726f6e3093e28f7b379800c1ae6c23b8d06c7894",
            "steady/extreme" to "af9edca0802f733c0c38207c1fba136bcb0043f1eb24f0978d7b1db6822674e6",
            "sparse/easy" to "c5479aa0f6bd88bc8d19ca6055a4a54450e2bbda4c1662f3048efb767bcb4564",
            "sparse/normal" to "be7a23ed0021fd035f011d03af61478ab93d7fb1c667db489ce550cb7e2c5c5f",
            "sparse/hard" to "146be40e80d9dcd0da3999509cdf3a70f1506c69fd32ff85394774dbe98b52ed",
            "sparse/extreme" to "213f7d548af8e8b02a3e96f48061e60a07e36bb69d4ef22878b6d90c172ff594",
            "band/easy" to "397652a7791aaf5c15aa8908e06b1933c99751cf1d9a1b2e7b8916b337138e56",
            "band/normal" to "8b6f40124dbb93e1f3e0f1d34c2997dda330d10bb4e117c1434c35c76f9b2674",
            "band/hard" to "10b5e6edbd97fe6ae79251678d5d5e4b77abafc97bc1c4c0a45d56c7acb6b6ec",
            "band/extreme" to "dcc7e9802399d57e7f34295327e791b781fa16bb86350446b4114f567ad8a18f",
        ),
        // Task 5.2: the analysis carries the song's parts; the generator does not take them yet, so the charts are v20's.
        "content-seeds-v20 / onset-analysis-v22-song-parts" to mapOf(
            "steady/easy" to "b56f77ceb4aa652a998645872a3f5f5105dc8558c30b2f165f3077eda9238723",
            "steady/normal" to "d136850448f253464eef32f511d4d593151f6aee13bd8efb78367e5dd2fecbf8",
            "steady/hard" to "0ffe770757ee8a451f57d08c72eb96cc582dbce490f94765efd515ab7dd5c6bd",
            "steady/extreme" to "18820775a3f9d36cd51cab04833f1ad7e2413284d2f3322e4f831426e48e3998",
            "sparse/easy" to "0a52176b66b001b4944dc08943af879c499972fc0d49ca0a7e5ac17b5597c008",
            "sparse/normal" to "9c782b6e881f4a0161258d8a4767158185b4379c6e918c5db75a35df6ffac2a9",
            "sparse/hard" to "f8ca5a75add7f32a1d0ed66370e8b38fa6c16b7918a7157d56189899b2a9771b",
            "sparse/extreme" to "18c02b210c5bee677171ee2584e438773330cc6b46c23e2b083780302c9b429b",
            "band/easy" to "cf34d9bf0e36372d2f5bddf9abfff292cfe097808d812444f8e00bb3e3bcdc5f",
            "band/normal" to "d9462dfd9736c69bed434784b59d4e6135c35387e481f0be238212bcbb2ea6e6",
            "band/hard" to "84784dace85c6accd9d559f0024afcddcd2aa65da5182b5839a61caee88108bd",
            "band/extreme" to "dbfe9e4ab8b3a94111f8c454cf473a24d2e49ce796712087da3137dff3b6db08",
        ),
        // Task 5.1: the analysis carries the bar starts; the generator does not take them yet, so the charts are v20's.
        "content-seeds-v20 / onset-analysis-v21-bar-starts" to mapOf(
            "steady/easy" to "b56f77ceb4aa652a998645872a3f5f5105dc8558c30b2f165f3077eda9238723",
            "steady/normal" to "d136850448f253464eef32f511d4d593151f6aee13bd8efb78367e5dd2fecbf8",
            "steady/hard" to "0ffe770757ee8a451f57d08c72eb96cc582dbce490f94765efd515ab7dd5c6bd",
            "steady/extreme" to "18820775a3f9d36cd51cab04833f1ad7e2413284d2f3322e4f831426e48e3998",
            "sparse/easy" to "0a52176b66b001b4944dc08943af879c499972fc0d49ca0a7e5ac17b5597c008",
            "sparse/normal" to "9c782b6e881f4a0161258d8a4767158185b4379c6e918c5db75a35df6ffac2a9",
            "sparse/hard" to "f8ca5a75add7f32a1d0ed66370e8b38fa6c16b7918a7157d56189899b2a9771b",
            "sparse/extreme" to "18c02b210c5bee677171ee2584e438773330cc6b46c23e2b083780302c9b429b",
            "band/easy" to "cf34d9bf0e36372d2f5bddf9abfff292cfe097808d812444f8e00bb3e3bcdc5f",
            "band/normal" to "d9462dfd9736c69bed434784b59d4e6135c35387e481f0be238212bcbb2ea6e6",
            "band/hard" to "84784dace85c6accd9d559f0024afcddcd2aa65da5182b5839a61caee88108bd",
            "band/extreme" to "dbfe9e4ab8b3a94111f8c454cf473a24d2e49ce796712087da3137dff3b6db08",
        ),
        // Release B (0.21.0-dev) froze mapper content-seeds-v20 with analysis onset-analysis-v20-beat-readers: never
        // rewrite these entries; a change of output needs a new mapper or analysis version.
        // Task 4.7: note times aligned to the measured divisions of the tracked beats; measured with lab android, checks, trace.
        "content-seeds-v20 / onset-analysis-v20-beat-readers" to mapOf(
            "steady/easy" to "b56f77ceb4aa652a998645872a3f5f5105dc8558c30b2f165f3077eda9238723",
            "steady/normal" to "d136850448f253464eef32f511d4d593151f6aee13bd8efb78367e5dd2fecbf8",
            "steady/hard" to "0ffe770757ee8a451f57d08c72eb96cc582dbce490f94765efd515ab7dd5c6bd",
            "steady/extreme" to "18820775a3f9d36cd51cab04833f1ad7e2413284d2f3322e4f831426e48e3998",
            "sparse/easy" to "0a52176b66b001b4944dc08943af879c499972fc0d49ca0a7e5ac17b5597c008",
            "sparse/normal" to "9c782b6e881f4a0161258d8a4767158185b4379c6e918c5db75a35df6ffac2a9",
            "sparse/hard" to "f8ca5a75add7f32a1d0ed66370e8b38fa6c16b7918a7157d56189899b2a9771b",
            "sparse/extreme" to "18c02b210c5bee677171ee2584e438773330cc6b46c23e2b083780302c9b429b",
            "band/easy" to "cf34d9bf0e36372d2f5bddf9abfff292cfe097808d812444f8e00bb3e3bcdc5f",
            "band/normal" to "d9462dfd9736c69bed434784b59d4e6135c35387e481f0be238212bcbb2ea6e6",
            "band/hard" to "84784dace85c6accd9d559f0024afcddcd2aa65da5182b5839a61caee88108bd",
            "band/extreme" to "dbfe9e4ab8b3a94111f8c454cf473a24d2e49ce796712087da3137dff3b6db08",
        ),
        // Task 4.6: one beat-level rule (the tracked beats'), the published tempo is the typical beat's.
        "content-seeds-v20 / onset-analysis-v19-one-level-rule" to mapOf(
            "steady/easy" to "b56f77ceb4aa652a998645872a3f5f5105dc8558c30b2f165f3077eda9238723",
            "steady/normal" to "d136850448f253464eef32f511d4d593151f6aee13bd8efb78367e5dd2fecbf8",
            "steady/hard" to "0ffe770757ee8a451f57d08c72eb96cc582dbce490f94765efd515ab7dd5c6bd",
            "steady/extreme" to "18820775a3f9d36cd51cab04833f1ad7e2413284d2f3322e4f831426e48e3998",
            "sparse/easy" to "0a52176b66b001b4944dc08943af879c499972fc0d49ca0a7e5ac17b5597c008",
            "sparse/normal" to "9c782b6e881f4a0161258d8a4767158185b4379c6e918c5db75a35df6ffac2a9",
            "sparse/hard" to "f8ca5a75add7f32a1d0ed66370e8b38fa6c16b7918a7157d56189899b2a9771b",
            "sparse/extreme" to "18c02b210c5bee677171ee2584e438773330cc6b46c23e2b083780302c9b429b",
            "band/easy" to "b6827bb9500edde43e007f10397d672e0be58b4c7ff57a943a3f7350ac18be6e",
            "band/normal" to "fdce45c9f24f690d0358f46f242bc7a92f27a6c3193f0449acbc0881a23a7831",
            "band/hard" to "924427a17977aeae305bc2522d175b5f53877f65d6c96f1e60704f146943685c",
            "band/extreme" to "ef47d052c550691e3722f9c06f14603b1e715610316899cc25e898f34c5daaa6",
        ),
        // Task 4.6: every layer supports the tracked beats; measured with lab android, beats, metrics, checks and trace.
        "content-seeds-v20 / onset-analysis-v18-beat-support" to mapOf(
            "steady/easy" to "b56f77ceb4aa652a998645872a3f5f5105dc8558c30b2f165f3077eda9238723",
            "steady/normal" to "d136850448f253464eef32f511d4d593151f6aee13bd8efb78367e5dd2fecbf8",
            "steady/hard" to "0ffe770757ee8a451f57d08c72eb96cc582dbce490f94765efd515ab7dd5c6bd",
            "steady/extreme" to "18820775a3f9d36cd51cab04833f1ad7e2413284d2f3322e4f831426e48e3998",
            "sparse/easy" to "0a52176b66b001b4944dc08943af879c499972fc0d49ca0a7e5ac17b5597c008",
            "sparse/normal" to "9c782b6e881f4a0161258d8a4767158185b4379c6e918c5db75a35df6ffac2a9",
            "sparse/hard" to "f8ca5a75add7f32a1d0ed66370e8b38fa6c16b7918a7157d56189899b2a9771b",
            "sparse/extreme" to "18c02b210c5bee677171ee2584e438773330cc6b46c23e2b083780302c9b429b",
            "band/easy" to "524f564cdf139bf05125a43d8c2b566eba21e87cb870b9e383609c229dc3ba28",
            "band/normal" to "64e2445f0d78825a0567e58863922b6efc27e581b3cbea051a5fd0851686ed09",
            "band/hard" to "a9c13aebcd59f3cf24e9a0398e152a38f169b70ddd09e70155f52bcd0950b3ba",
            "band/extreme" to "372735c13f60f539ee289c9a0f71343981b74fe5b13ecfb54ad55ee3cd583b83",
        ),
        // Task 4.6: hold ends on the tracked beat grid, one trust rule (BeatTrust); measured with lab android, metrics, checks, trace.
        "content-seeds-v20 / onset-analysis-v17-beats" to mapOf(
            "steady/easy" to "b56f77ceb4aa652a998645872a3f5f5105dc8558c30b2f165f3077eda9238723",
            "steady/normal" to "d136850448f253464eef32f511d4d593151f6aee13bd8efb78367e5dd2fecbf8",
            "steady/hard" to "0ffe770757ee8a451f57d08c72eb96cc582dbce490f94765efd515ab7dd5c6bd",
            "steady/extreme" to "18820775a3f9d36cd51cab04833f1ad7e2413284d2f3322e4f831426e48e3998",
            "sparse/easy" to "0a52176b66b001b4944dc08943af879c499972fc0d49ca0a7e5ac17b5597c008",
            "sparse/normal" to "9c782b6e881f4a0161258d8a4767158185b4379c6e918c5db75a35df6ffac2a9",
            "sparse/hard" to "f8ca5a75add7f32a1d0ed66370e8b38fa6c16b7918a7157d56189899b2a9771b",
            "sparse/extreme" to "18c02b210c5bee677171ee2584e438773330cc6b46c23e2b083780302c9b429b",
            "band/easy" to "524f564cdf139bf05125a43d8c2b566eba21e87cb870b9e383609c229dc3ba28",
            "band/normal" to "64e2445f0d78825a0567e58863922b6efc27e581b3cbea051a5fd0851686ed09",
            "band/hard" to "a9c13aebcd59f3cf24e9a0398e152a38f169b70ddd09e70155f52bcd0950b3ba",
            "band/extreme" to "372735c13f60f539ee289c9a0f71343981b74fe5b13ecfb54ad55ee3cd583b83",
        ),
        // Task 4.6: the passed beats must be filler, the phase may sit on any position; same charts as v15.
        "content-seeds-v20 / onset-analysis-v16-backbeat" to mapOf(
            "steady/easy" to "12ae59f8f6a778e62fa27be1a8ae749444a2920767c9b5d66e52c000f0772021",
            "steady/normal" to "4ce8901b6dd154995e822bbe2a302dc9f65e9ecec64ceda8e6109f3b3303a1a2",
            "steady/hard" to "0b5acd8ff22eeaed98a9620d5adb44ca1869f7ada024cc349c245c1652c96d66",
            "steady/extreme" to "191b78202fc5f73ea9487e4ff436b217d22a457512a88fa8ab5ea1225b5ba14c",
            "sparse/easy" to "3f3ac00a65effa167387dded83c0b73b376ee7ae99994c28e998abd38e33782c",
            "sparse/normal" to "19228ecaa282eb7de72345e59c78897e6f336f76d5a727eed306a03cd37fd9d3",
            "sparse/hard" to "fe1f3f94fd28200023705f5c068ddda50b8a20659d362ea6d01061ceb5401e47",
            "sparse/extreme" to "662455aca0048f2964bdd9c2fb03cb7b864201d94aa8404998b7aa261d18f1d4",
            "band/easy" to "c8317ffd99f892e0c8c93bb855b9b0691ed7d52d5dc5eba22ab9062f4ac45ce3",
            "band/normal" to "0f9a285438141520745cefe52b5021b3884c475112bae8594577f0c9fb5746ad",
            "band/hard" to "9e08d7278c4f327d3c140928dcbb5ec34bce3b29d5614fa07185b65eefa20722",
            "band/extreme" to "b6cffe2df3063f6328f46e8d4be9287cd7639b5ad0fecc47101a94f910c315f7",
        ),
        // Task 4.6: the beat is the level the strong attacks keep; measured with lab synth (tempo), android and checks.
        "content-seeds-v20 / onset-analysis-v15-beat-level" to mapOf(
            "steady/easy" to "12ae59f8f6a778e62fa27be1a8ae749444a2920767c9b5d66e52c000f0772021",
            "steady/normal" to "4ce8901b6dd154995e822bbe2a302dc9f65e9ecec64ceda8e6109f3b3303a1a2",
            "steady/hard" to "0b5acd8ff22eeaed98a9620d5adb44ca1869f7ada024cc349c245c1652c96d66",
            "steady/extreme" to "191b78202fc5f73ea9487e4ff436b217d22a457512a88fa8ab5ea1225b5ba14c",
            "sparse/easy" to "3f3ac00a65effa167387dded83c0b73b376ee7ae99994c28e998abd38e33782c",
            "sparse/normal" to "19228ecaa282eb7de72345e59c78897e6f336f76d5a727eed306a03cd37fd9d3",
            "sparse/hard" to "fe1f3f94fd28200023705f5c068ddda50b8a20659d362ea6d01061ceb5401e47",
            "sparse/extreme" to "662455aca0048f2964bdd9c2fb03cb7b864201d94aa8404998b7aa261d18f1d4",
            "band/easy" to "c8317ffd99f892e0c8c93bb855b9b0691ed7d52d5dc5eba22ab9062f4ac45ce3",
            "band/normal" to "0f9a285438141520745cefe52b5021b3884c475112bae8594577f0c9fb5746ad",
            "band/hard" to "9e08d7278c4f327d3c140928dcbb5ec34bce3b29d5614fa07185b65eefa20722",
            "band/extreme" to "b6cffe2df3063f6328f46e8d4be9287cd7639b5ad0fecc47101a94f910c315f7",
        ),
        // Task 4.8: draws keyed by attack time slots with one seed for all levels (mapper v20, working version until release B).
        "content-seeds-v20 / onset-analysis-v14-strict-math" to mapOf(
            "steady/easy" to "12ae59f8f6a778e62fa27be1a8ae749444a2920767c9b5d66e52c000f0772021",
            "steady/normal" to "4ce8901b6dd154995e822bbe2a302dc9f65e9ecec64ceda8e6109f3b3303a1a2",
            "steady/hard" to "0b5acd8ff22eeaed98a9620d5adb44ca1869f7ada024cc349c245c1652c96d66",
            "steady/extreme" to "191b78202fc5f73ea9487e4ff436b217d22a457512a88fa8ab5ea1225b5ba14c",
            "sparse/easy" to "3f3ac00a65effa167387dded83c0b73b376ee7ae99994c28e998abd38e33782c",
            "sparse/normal" to "19228ecaa282eb7de72345e59c78897e6f336f76d5a727eed306a03cd37fd9d3",
            "sparse/hard" to "fe1f3f94fd28200023705f5c068ddda50b8a20659d362ea6d01061ceb5401e47",
            "sparse/extreme" to "662455aca0048f2964bdd9c2fb03cb7b864201d94aa8404998b7aa261d18f1d4",
            "band/easy" to "c8317ffd99f892e0c8c93bb855b9b0691ed7d52d5dc5eba22ab9062f4ac45ce3",
            "band/normal" to "0f9a285438141520745cefe52b5021b3884c475112bae8594577f0c9fb5746ad",
            "band/hard" to "9e08d7278c4f327d3c140928dcbb5ec34bce3b29d5614fa07185b65eefa20722",
            "band/extreme" to "b6cffe2df3063f6328f46e8d4be9287cd7639b5ad0fecc47101a94f910c315f7",
        ),
        // Task 4.9: StrictMath in analysis and generator; compared with v13 by lab android, diff and checks.
        "expressive-tiers-v19 / onset-analysis-v14-strict-math" to mapOf(
            "steady/easy" to "5ee936bcf3b70c2c745287392298b139d6414a732405dc339686d2f3f28ec78c",
            "steady/normal" to "27f28c049f66d26190d956b43ddac6cf93f0677805be368cf4087b597d2d7c7f",
            "steady/hard" to "e0bf3091a398028cc5b3134df7a875493dde44e85d09da3655310daf7a866f53",
            "steady/extreme" to "0f31540a06db28ec49121734e3a0ccb5351557605a688e36432956359e7d7a7f",
            "sparse/easy" to "9b10a8e7c9c749892102452b17b01d2fd657697ec603d5261b3c2030a0970410",
            "sparse/normal" to "b045bfb1ef49961f3c019749df975576b9c1fa6a0d294db9ce59bfed4c86da91",
            "sparse/hard" to "61be62cbccb04da77e2571992728afa3f927a3e833e89cd0a79276abce584b6b",
            "sparse/extreme" to "92262ab093e3fa58d5916cbf04339179aed2bb5f22426eb066c5c81f616c9a73",
            "band/easy" to "851a86df5b3cc65b73f5b1c558cccc857df8d3eec4373c38fb593d45abe87ff6",
            "band/normal" to "31bd1584b4db28bd73de41503c7f1e1374336187a2260dfa7714e7aff3613971",
            "band/hard" to "1698d3747b74bef39c86e2137c5e6b3475dd90a53cac8312de5871e5062ba561",
            "band/extreme" to "2cb7de05dac0214b47aeee01d3907f358cff3339df9dd7d4686f6abc96e82625",
        ),
        // Task 4.5: weak onsets that only change the level (tremolo) dropped; measured with lab synth, onsets, meta and checks.
        "expressive-tiers-v19 / onset-analysis-v13-tremolo-filter" to mapOf(
            "steady/easy" to "5ee936bcf3b70c2c745287392298b139d6414a732405dc339686d2f3f28ec78c",
            "steady/normal" to "27f28c049f66d26190d956b43ddac6cf93f0677805be368cf4087b597d2d7c7f",
            "steady/hard" to "e0bf3091a398028cc5b3134df7a875493dde44e85d09da3655310daf7a866f53",
            "steady/extreme" to "0f31540a06db28ec49121734e3a0ccb5351557605a688e36432956359e7d7a7f",
            "sparse/easy" to "9b10a8e7c9c749892102452b17b01d2fd657697ec603d5261b3c2030a0970410",
            "sparse/normal" to "b045bfb1ef49961f3c019749df975576b9c1fa6a0d294db9ce59bfed4c86da91",
            "sparse/hard" to "61be62cbccb04da77e2571992728afa3f927a3e833e89cd0a79276abce584b6b",
            "sparse/extreme" to "92262ab093e3fa58d5916cbf04339179aed2bb5f22426eb066c5c81f616c9a73",
            "band/easy" to "851a86df5b3cc65b73f5b1c558cccc857df8d3eec4373c38fb593d45abe87ff6",
            "band/normal" to "31bd1584b4db28bd73de41503c7f1e1374336187a2260dfa7714e7aff3613971",
            "band/hard" to "1698d3747b74bef39c86e2137c5e6b3475dd90a53cac8312de5871e5062ba561",
            "band/extreme" to "2cb7de05dac0214b47aeee01d3907f358cff3339df9dd7d4686f6abc96e82625",
        ),
        // Task 4.5: vibrato max filter in the melody layer; measured with lab synth, meta, android diff and checks.
        "expressive-tiers-v19 / onset-analysis-v12-vibrato-filter" to mapOf(
            "steady/easy" to "5ee936bcf3b70c2c745287392298b139d6414a732405dc339686d2f3f28ec78c",
            "steady/normal" to "27f28c049f66d26190d956b43ddac6cf93f0677805be368cf4087b597d2d7c7f",
            "steady/hard" to "e0bf3091a398028cc5b3134df7a875493dde44e85d09da3655310daf7a866f53",
            "steady/extreme" to "0f31540a06db28ec49121734e3a0ccb5351557605a688e36432956359e7d7a7f",
            "sparse/easy" to "9b10a8e7c9c749892102452b17b01d2fd657697ec603d5261b3c2030a0970410",
            "sparse/normal" to "b045bfb1ef49961f3c019749df975576b9c1fa6a0d294db9ce59bfed4c86da91",
            "sparse/hard" to "61be62cbccb04da77e2571992728afa3f927a3e833e89cd0a79276abce584b6b",
            "sparse/extreme" to "92262ab093e3fa58d5916cbf04339179aed2bb5f22426eb066c5c81f616c9a73",
            "band/easy" to "851a86df5b3cc65b73f5b1c558cccc857df8d3eec4373c38fb593d45abe87ff6",
            "band/normal" to "31bd1584b4db28bd73de41503c7f1e1374336187a2260dfa7714e7aff3613971",
            "band/hard" to "1698d3747b74bef39c86e2137c5e6b3475dd90a53cac8312de5871e5062ba561",
            "band/extreme" to "2cb7de05dac0214b47aeee01d3907f358cff3339df9dd7d4686f6abc96e82625",
        ),
        // Task 4.2: near-duplicate events merged in every layer; measured with lab meta, onsets, synth and checks.
        "expressive-tiers-v19 / onset-analysis-v11-no-duplicates" to mapOf(
            "steady/easy" to "5ee936bcf3b70c2c745287392298b139d6414a732405dc339686d2f3f28ec78c",
            "steady/normal" to "27f28c049f66d26190d956b43ddac6cf93f0677805be368cf4087b597d2d7c7f",
            "steady/hard" to "e0bf3091a398028cc5b3134df7a875493dde44e85d09da3655310daf7a866f53",
            "steady/extreme" to "0f31540a06db28ec49121734e3a0ccb5351557605a688e36432956359e7d7a7f",
            "sparse/easy" to "9b10a8e7c9c749892102452b17b01d2fd657697ec603d5261b3c2030a0970410",
            "sparse/normal" to "b045bfb1ef49961f3c019749df975576b9c1fa6a0d294db9ce59bfed4c86da91",
            "sparse/hard" to "61be62cbccb04da77e2571992728afa3f927a3e833e89cd0a79276abce584b6b",
            "sparse/extreme" to "92262ab093e3fa58d5916cbf04339179aed2bb5f22426eb066c5c81f616c9a73",
            "band/easy" to "851a86df5b3cc65b73f5b1c558cccc857df8d3eec4373c38fb593d45abe87ff6",
            "band/normal" to "31bd1584b4db28bd73de41503c7f1e1374336187a2260dfa7714e7aff3613971",
            "band/hard" to "1698d3747b74bef39c86e2137c5e6b3475dd90a53cac8312de5871e5062ba561",
            "band/extreme" to "2cb7de05dac0214b47aeee01d3907f358cff3339df9dd7d4686f6abc96e82625",
        ),
        // Task 4.1, second step: onsets at a quarter of their local power rise; measured with lab synth, onsets, meta and checks.
        "expressive-tiers-v19 / onset-analysis-v10-quarter-rise" to mapOf(
            "steady/easy" to "5ee936bcf3b70c2c745287392298b139d6414a732405dc339686d2f3f28ec78c",
            "steady/normal" to "27f28c049f66d26190d956b43ddac6cf93f0677805be368cf4087b597d2d7c7f",
            "steady/hard" to "e0bf3091a398028cc5b3134df7a875493dde44e85d09da3655310daf7a866f53",
            "steady/extreme" to "0f31540a06db28ec49121734e3a0ccb5351557605a688e36432956359e7d7a7f",
            "sparse/easy" to "9b10a8e7c9c749892102452b17b01d2fd657697ec603d5261b3c2030a0970410",
            "sparse/normal" to "b045bfb1ef49961f3c019749df975576b9c1fa6a0d294db9ce59bfed4c86da91",
            "sparse/hard" to "61be62cbccb04da77e2571992728afa3f927a3e833e89cd0a79276abce584b6b",
            "sparse/extreme" to "92262ab093e3fa58d5916cbf04339179aed2bb5f22426eb066c5c81f616c9a73",
            "band/easy" to "19e5a30298a95e7c85407a6f611f1c9a0f4844b8f96f0f7635768582495ba19d",
            "band/normal" to "898d3e0b9beba291723e45c4e5388915d3f295d28721e7967fb8c9c61430e403",
            "band/hard" to "0c29f46bfe99955d76e5c80965cb80b4111babdf767118372bd2f543743ac572",
            "band/extreme" to "7b6492ad8a8bc52786ae80242ab3e4d0f659d19a51c7138890708b823d5771e5",
        ),
        // Task 4.1: fine onset timing; measured with lab meta, onsets, synth and checks.
        "expressive-tiers-v19 / onset-analysis-v9-fine-timing" to mapOf(
            "steady/easy" to "5ee936bcf3b70c2c745287392298b139d6414a732405dc339686d2f3f28ec78c",
            "steady/normal" to "27f28c049f66d26190d956b43ddac6cf93f0677805be368cf4087b597d2d7c7f",
            "steady/hard" to "e0bf3091a398028cc5b3134df7a875493dde44e85d09da3655310daf7a866f53",
            "steady/extreme" to "0f31540a06db28ec49121734e3a0ccb5351557605a688e36432956359e7d7a7f",
            "sparse/easy" to "9b10a8e7c9c749892102452b17b01d2fd657697ec603d5261b3c2030a0970410",
            "sparse/normal" to "b045bfb1ef49961f3c019749df975576b9c1fa6a0d294db9ce59bfed4c86da91",
            "sparse/hard" to "61be62cbccb04da77e2571992728afa3f927a3e833e89cd0a79276abce584b6b",
            "sparse/extreme" to "92262ab093e3fa58d5916cbf04339179aed2bb5f22426eb066c5c81f616c9a73",
            "band/easy" to "0737c8de4721c46425fceb19c4764a723366e121aad1310865a04c7767e8bd45",
            "band/normal" to "50d40c3bbeaaddb1595ae18a8287f84332b5f39f94f2e9927c88490afc822d55",
            "band/hard" to "990092215722d0bec530ba78f901b3b4c838dacb8193e2c634a0804601901161",
            "band/extreme" to "482b81d172e5f1eaa953094193a502cdee046bfdd25d72096eb526792354550e",
        ),
        "expressive-tiers-v19 / onset-analysis-v8-bass-continuity" to mapOf(
            "steady/easy" to "5ee936bcf3b70c2c745287392298b139d6414a732405dc339686d2f3f28ec78c",
            "steady/normal" to "27f28c049f66d26190d956b43ddac6cf93f0677805be368cf4087b597d2d7c7f",
            "steady/hard" to "e0bf3091a398028cc5b3134df7a875493dde44e85d09da3655310daf7a866f53",
            "steady/extreme" to "0f31540a06db28ec49121734e3a0ccb5351557605a688e36432956359e7d7a7f",
            "sparse/easy" to "9b10a8e7c9c749892102452b17b01d2fd657697ec603d5261b3c2030a0970410",
            "sparse/normal" to "b045bfb1ef49961f3c019749df975576b9c1fa6a0d294db9ce59bfed4c86da91",
            "sparse/hard" to "61be62cbccb04da77e2571992728afa3f927a3e833e89cd0a79276abce584b6b",
            "sparse/extreme" to "92262ab093e3fa58d5916cbf04339179aed2bb5f22426eb066c5c81f616c9a73",
            "band/easy" to "e29958c9d07e29500b950ca594dc1f4461fb9e8d69440df872dbc292c47d0825",
            "band/normal" to "e02efb848fdcc17eadf1aced25b6ef1e3fa5a4342c87a6509ba0de84c1199b8a",
            "band/hard" to "42567bee43d4d19f5730afc8416d1a030d02d3d747ce2fa6cafedb1c38fd1028",
            "band/extreme" to "18263637bde10a7b037de9fbb55379fa379e5eefb953bd3622cb4c1d987dafa0",
        ),
    )

    @Test fun `chart output changes only together with a version`() {
        val actual = actual()
        val key = "${ChartGenerator.ALGORITHM_VERSION} / ${AudioAnalyzer.ANALYSIS_VERSION}"
        val expected = golden[key]
            ?: return fail("No golden charts for $key. For a new version, measure the change with scripts/lab.sh, " +
                "then add this entry to GoldenChartsTest:\n${entry(key, actual)}")
        val changed = actual.keys.filter { expected[it] != actual[it] }
        assertTrue("Chart output changed for ${changed.joinToString()} while the versions stayed $key. If the change is " +
            "intended, raise ChartGenerator.ALGORITHM_VERSION (and HoldGame.scoringVersionFor) or AudioAnalyzer.ANALYSIS_VERSION, " +
            "measure it with scripts/lab.sh and add the new entry:\n${entry("<new versions>", actual)}",
            changed.isEmpty() && expected.keys == actual.keys)
    }

    @Test fun `golden inputs are deterministic and exercise the generator`() {
        assertEquals(actual(), actual())
        for ((name, analysis) in cases()) for (level in Difficulty.values()) {
            val chart = ChartGenerator.generate(analysis, level, 0)
            assertTrue("$name/$level has no notes", chart.notes.isNotEmpty())
            HoldGame.validateChart(chart)
        }
        // Every kind of note appears in the golden charts. Since tasks 6.2 and 6.3 holds and swipes go only where the music
        // asks for them, so they need not all be on one level of one song.
        val charts = cases().flatMap { (_, analysis) -> Difficulty.values().map { ChartGenerator.generate(analysis, it, 0) } }
        val steady = Difficulty.values().map { ChartGenerator.generate(steady(), it, 0) }
        assertTrue("holds", steady.any { chart -> chart.notes.any { it.endTimeSeconds != null } })
        assertTrue("arrows", steady.any { chart -> chart.notes.any { it.swipe != null } })
        assertTrue("chords", steady.any { chart -> chart.notes.groupBy { it.timeSeconds }.values.any { it.size == 2 } })
        assertTrue("every case has holds or swipes", charts.count { chart -> chart.notes.any { it.endTimeSeconds != null || it.swipe != null } } >= 6)
    }

    private fun actual(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((name, analysis) in cases()) for (level in Difficulty.values()) {
            out["$name/${level.name.lowercase()}"] = sha256(ChartGenerator.generate(analysis, level, 0).toCanonicalJson())
        }
        return out
    }

    private fun entry(key: String, hashes: Map<String, String>) = buildString {
        append("        \"").append(key).append("\" to mapOf(\n")
        for ((case, hash) in hashes) append("            \"").append(case).append("\" to \"").append(hash).append("\",\n")
        append("        ),")
    }

    /** Mapper v27 changes only what somebody sings: without singing every map stays that of v26. Remove with the next mapper. */
    @Test fun `a song nobody sings in keeps its maps of mapper v26`() {
        val before = golden.getValue("mixed-support-v26 / onset-analysis-v30-hits-under-tones")
        for ((name, analysis) in cases()) for (level in Difficulty.values()) {
            val expected = before["$name/${level.name.lowercase()}"] ?: continue
            val chart = ChartGenerator.generate(analysis.copy(singing = emptyList(), syllables = emptyList()), level, 0)
            assertEquals("$name/$level", expected, sha256(chart.toCanonicalJson().replace(ChartGenerator.ALGORITHM_VERSION, "mixed-support-v26")))
        }
    }

    /**
     * A hand-built steady song, the same one sung (mapper v27), an irregular sparse one without tempo, and the analyzer's view
     * of a synthetic band.
     */
    private fun cases(): List<Pair<String, AudioAnalysis>> = listOf("steady" to steady(), "sung" to sung(), "sparse" to sparse(), "band" to band())

    /** The steady song with a voice in 10-26 s and 34-50 s: syllables on and between the attacks, some sure and some not. */
    private fun sung(): AudioAnalysis {
        val steps = doubleArrayOf(.5, .25, .75, .5, 1.0, .5, .37, .13)
        val syllables = mutableListOf<Onset>()
        for (verse in listOf(10.0, 34.0)) {
            var t = verse + .03
            var i = 0
            while (t < verse + 16) { syllables += Onset(t, if (i % 5 == 3) .3 else .8); t += steps[i++ % steps.size] }
        }
        return steady().copy(singing = listOf(SungStretch(10.0, 26.0), SungStretch(34.0, 50.0)), syllables = syllables)
    }

    private fun steady(): AudioAnalysis {
        val onsets = (0 until 240).map { i ->
            val t = 2.0 + i * .25
            val strength = when { i % 16 == 0 -> 1.0; i % 4 == 0 -> .8; i % 2 == 0 -> .5; else -> .3 }
            Onset(t, strength, if (i % 4 == 0) .9 else null, recurringStrike = i % 16 == 8)
        }
        return AudioAnalysis(64.0, "b".repeat(64), 11025, 120.0, onsets,
            listOf(BoundaryCandidate(16.0, .9), BoundaryCandidate(32.0, .7), BoundaryCandidate(48.0, .8)),
            AudioAnalyzer.ANALYSIS_VERSION, TempoEstimate(120.0, 0.0, 2, .9, false, listOf(TempoCandidate(60.0, 4, .5))),
            List(1280) { if (it in 600 until 680) -30 else -14 },
            percussion = (0 until 120).map { Onset(2.125 + it * .5, .2) },
            // Task 6.2: the bass rings most of each second, so there are held tones to hold.
            bass = (0 until 60).map { Onset(2.0 + it, .6, .8, sound = OnsetSound(.8, .2, 0.0, .9, 3.0)) },
            melody = (0 until 80).map { Onset(2.0 + it * .75, .5, .7) },
            window = SongWindow(1.0, 63.0), playableFloorDb = -50,
            // Task 6.3: beats and bars, so it has phrases whose ends take swipes.
            beats = (0 until 120).map { Beat(2.0 + it * .5, .9) }, bars = (0 until 30).map { Bar(2.0 + it * 2.0, .5) })
    }

    private fun sparse(): AudioAnalysis {
        var seed = 12345L
        fun next(): Double { seed = seed * 6364136223846793005L + 1442695040888963407L; return (seed ushr 11) / (1L shl 53).toDouble() }
        var t = 1.5
        val onsets = mutableListOf<Onset>()
        while (t < 43.0) { onsets += Onset(t, .2 + .8 * next()); t += .35 + 2.2 * next() }
        return AudioAnalysis(45.0, "c".repeat(64), 11025, null, onsets, emptyList(), AudioAnalyzer.ANALYSIS_VERSION,
            energyDb = List(900) { -20 })
    }

    private fun band(): AudioAnalysis {
        val rate = 11025
        val pcm = FloatArray(24 * rate)
        val melody = listOf(0, 4, 7, 4, 9, 7, 4, 2)
        for (i in 2 * rate until 22 * rate) {
            val t = i.toDouble() / rate - 2
            val kick = t % .5
            val hat = (t + .25) % .5
            val bassNote = t % 2.0
            val bassHz = if ((t / 2).toInt() % 2 == 0) 55.0 else 73.42
            val melodyNote = t % .5
            val melodyHz = 440 * 2.0.pow(melody[(t / .5).toInt() % melody.size] / 12.0)
            pcm[i] = (.45 * exp(-11 * kick) * sin(2 * PI * 96 * kick) +
                .02 * exp(-90 * hat) * sin(2 * PI * 3200 * hat) +
                .22 * min(1.0, bassNote / .01) * exp(-.6 * bassNote) * sin(2 * PI * bassHz * t) +
                .12 * min(1.0, melodyNote / .03) * exp(-2.5 * melodyNote) * sin(2 * PI * melodyHz * t)).toFloat()
        }
        return AudioAnalyzer.analyze(pcm, rate)
    }

    private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
