package io.github.topiautio.blemeshctl.timer

/** Exact outputs of Python `blemeshctl.timers.fade_program_text`; generated, do not edit by hand. */
object FadeGoldenVectors {
    class Vector(val name: String, val color: String?, val white: Boolean, val from: Int, val to: Int?, val overSeconds: Int, val description: String, val text: String)

    val all: List<Vector> = listOf(
        Vector("colourToOff1m", "ff8800", false, 100, null, 60, "fade ff8800 100->off over 1m",
            "# fade ff8800 100->off over 1m\n" +
            "color ff8800 100\n" +
            "wait 2s\n" +
            "color ff8800 97\n" +
            "wait 2s\n" +
            "color ff8800 93\n" +
            "wait 2s\n" +
            "color ff8800 90\n" +
            "wait 2s\n" +
            "color ff8800 86\n" +
            "wait 2s\n" +
            "color ff8800 83\n" +
            "wait 2s\n" +
            "color ff8800 80\n" +
            "wait 2s\n" +
            "color ff8800 76\n" +
            "wait 2s\n" +
            "color ff8800 73\n" +
            "wait 2s\n" +
            "color ff8800 69\n" +
            "wait 2s\n" +
            "color ff8800 66\n" +
            "wait 2s\n" +
            "color ff8800 62\n" +
            "wait 2s\n" +
            "color ff8800 59\n" +
            "wait 2s\n" +
            "color ff8800 56\n" +
            "wait 2s\n" +
            "color ff8800 52\n" +
            "wait 2s\n" +
            "color ff8800 49\n" +
            "wait 2s\n" +
            "color ff8800 45\n" +
            "wait 2s\n" +
            "color ff8800 42\n" +
            "wait 2s\n" +
            "color ff8800 39\n" +
            "wait 2s\n" +
            "color ff8800 35\n" +
            "wait 2s\n" +
            "color ff8800 32\n" +
            "wait 2s\n" +
            "color ff8800 28\n" +
            "wait 2s\n" +
            "color ff8800 25\n" +
            "wait 2s\n" +
            "color ff8800 21\n" +
            "wait 2s\n" +
            "color ff8800 18\n" +
            "wait 2s\n" +
            "color ff8800 15\n" +
            "wait 2s\n" +
            "color ff8800 11\n" +
            "wait 2s\n" +
            "color ff8800 8\n" +
            "wait 2s\n" +
            "color ff8800 4\n" +
            "wait 2s\n" +
            "color ff8800 1\n" +
            "wait 2s\n" +
            "off\n"),
        Vector("colourToOff20m", "ff8800", false, 100, null, 1200, "fade ff8800 100->off over 20m",
            "# fade ff8800 100->off over 20m\n" +
            "color ff8800 100\n" +
            "wait 12s\n" +
            "color ff8800 99\n" +
            "wait 12s\n" +
            "color ff8800 98\n" +
            "wait 12s\n" +
            "color ff8800 97\n" +
            "wait 12s\n" +
            "color ff8800 96\n" +
            "wait 12s\n" +
            "color ff8800 95\n" +
            "wait 12s\n" +
            "color ff8800 94\n" +
            "wait 12s\n" +
            "color ff8800 93\n" +
            "wait 12s\n" +
            "color ff8800 92\n" +
            "wait 12s\n" +
            "color ff8800 91\n" +
            "wait 12s\n" +
            "color ff8800 90\n" +
            "wait 12s\n" +
            "color ff8800 89\n" +
            "wait 12s\n" +
            "color ff8800 88\n" +
            "wait 12s\n" +
            "color ff8800 87\n" +
            "wait 12s\n" +
            "color ff8800 86\n" +
            "wait 12s\n" +
            "color ff8800 85\n" +
            "wait 12s\n" +
            "color ff8800 84\n" +
            "wait 12s\n" +
            "color ff8800 83\n" +
            "wait 12s\n" +
            "color ff8800 82\n" +
            "wait 12s\n" +
            "color ff8800 81\n" +
            "wait 12s\n" +
            "color ff8800 80\n" +
            "wait 12s\n" +
            "color ff8800 79\n" +
            "wait 12s\n" +
            "color ff8800 78\n" +
            "wait 12s\n" +
            "color ff8800 77\n" +
            "wait 12s\n" +
            "color ff8800 76\n" +
            "wait 12s\n" +
            "color ff8800 75\n" +
            "wait 12s\n" +
            "color ff8800 74\n" +
            "wait 12s\n" +
            "color ff8800 73\n" +
            "wait 12s\n" +
            "color ff8800 72\n" +
            "wait 12s\n" +
            "color ff8800 71\n" +
            "wait 12s\n" +
            "color ff8800 70\n" +
            "wait 12s\n" +
            "color ff8800 69\n" +
            "wait 12s\n" +
            "color ff8800 68\n" +
            "wait 12s\n" +
            "color ff8800 67\n" +
            "wait 12s\n" +
            "color ff8800 66\n" +
            "wait 12s\n" +
            "color ff8800 65\n" +
            "wait 12s\n" +
            "color ff8800 64\n" +
            "wait 12s\n" +
            "color ff8800 63\n" +
            "wait 12s\n" +
            "color ff8800 62\n" +
            "wait 12s\n" +
            "color ff8800 61\n" +
            "wait 12s\n" +
            "color ff8800 60\n" +
            "wait 12s\n" +
            "color ff8800 59\n" +
            "wait 12s\n" +
            "color ff8800 58\n" +
            "wait 12s\n" +
            "color ff8800 57\n" +
            "wait 12s\n" +
            "color ff8800 56\n" +
            "wait 12s\n" +
            "color ff8800 55\n" +
            "wait 12s\n" +
            "color ff8800 54\n" +
            "wait 12s\n" +
            "color ff8800 53\n" +
            "wait 12s\n" +
            "color ff8800 52\n" +
            "wait 12s\n" +
            "color ff8800 51\n" +
            "wait 12s\n" +
            "color ff8800 50\n" +
            "wait 12s\n" +
            "color ff8800 49\n" +
            "wait 12s\n" +
            "color ff8800 48\n" +
            "wait 12s\n" +
            "color ff8800 47\n" +
            "wait 12s\n" +
            "color ff8800 46\n" +
            "wait 12s\n" +
            "color ff8800 45\n" +
            "wait 12s\n" +
            "color ff8800 44\n" +
            "wait 12s\n" +
            "color ff8800 43\n" +
            "wait 12s\n" +
            "color ff8800 42\n" +
            "wait 12s\n" +
            "color ff8800 41\n" +
            "wait 12s\n" +
            "color ff8800 40\n" +
            "wait 12s\n" +
            "color ff8800 39\n" +
            "wait 12s\n" +
            "color ff8800 38\n" +
            "wait 12s\n" +
            "color ff8800 37\n" +
            "wait 12s\n" +
            "color ff8800 36\n" +
            "wait 12s\n" +
            "color ff8800 35\n" +
            "wait 12s\n" +
            "color ff8800 34\n" +
            "wait 12s\n" +
            "color ff8800 33\n" +
            "wait 12s\n" +
            "color ff8800 32\n" +
            "wait 12s\n" +
            "color ff8800 31\n" +
            "wait 12s\n" +
            "color ff8800 30\n" +
            "wait 12s\n" +
            "color ff8800 29\n" +
            "wait 12s\n" +
            "color ff8800 28\n" +
            "wait 12s\n" +
            "color ff8800 27\n" +
            "wait 12s\n" +
            "color ff8800 26\n" +
            "wait 12s\n" +
            "color ff8800 25\n" +
            "wait 12s\n" +
            "color ff8800 24\n" +
            "wait 12s\n" +
            "color ff8800 23\n" +
            "wait 12s\n" +
            "color ff8800 22\n" +
            "wait 12s\n" +
            "color ff8800 21\n" +
            "wait 12s\n" +
            "color ff8800 20\n" +
            "wait 12s\n" +
            "color ff8800 19\n" +
            "wait 12s\n" +
            "color ff8800 18\n" +
            "wait 12s\n" +
            "color ff8800 17\n" +
            "wait 12s\n" +
            "color ff8800 16\n" +
            "wait 12s\n" +
            "color ff8800 15\n" +
            "wait 12s\n" +
            "color ff8800 14\n" +
            "wait 12s\n" +
            "color ff8800 13\n" +
            "wait 12s\n" +
            "color ff8800 12\n" +
            "wait 12s\n" +
            "color ff8800 11\n" +
            "wait 12s\n" +
            "color ff8800 10\n" +
            "wait 12s\n" +
            "color ff8800 9\n" +
            "wait 12s\n" +
            "color ff8800 8\n" +
            "wait 12s\n" +
            "color ff8800 7\n" +
            "wait 12s\n" +
            "color ff8800 6\n" +
            "wait 12s\n" +
            "color ff8800 5\n" +
            "wait 12s\n" +
            "color ff8800 4\n" +
            "wait 12s\n" +
            "color ff8800 3\n" +
            "wait 12s\n" +
            "color ff8800 2\n" +
            "wait 12s\n" +
            "color ff8800 1\n" +
            "wait 12s\n" +
            "off\n"),
        Vector("colourToOff24h", "FF8800", false, 100, null, 86400, "fade ff8800 100->off over 24h",
            "# fade ff8800 100->off over 24h\n" +
            "color ff8800 100\n" +
            "wait 864s\n" +
            "color ff8800 99\n" +
            "wait 864s\n" +
            "color ff8800 98\n" +
            "wait 864s\n" +
            "color ff8800 97\n" +
            "wait 864s\n" +
            "color ff8800 96\n" +
            "wait 864s\n" +
            "color ff8800 95\n" +
            "wait 864s\n" +
            "color ff8800 94\n" +
            "wait 864s\n" +
            "color ff8800 93\n" +
            "wait 864s\n" +
            "color ff8800 92\n" +
            "wait 864s\n" +
            "color ff8800 91\n" +
            "wait 864s\n" +
            "color ff8800 90\n" +
            "wait 864s\n" +
            "color ff8800 89\n" +
            "wait 864s\n" +
            "color ff8800 88\n" +
            "wait 864s\n" +
            "color ff8800 87\n" +
            "wait 864s\n" +
            "color ff8800 86\n" +
            "wait 864s\n" +
            "color ff8800 85\n" +
            "wait 864s\n" +
            "color ff8800 84\n" +
            "wait 864s\n" +
            "color ff8800 83\n" +
            "wait 864s\n" +
            "color ff8800 82\n" +
            "wait 864s\n" +
            "color ff8800 81\n" +
            "wait 864s\n" +
            "color ff8800 80\n" +
            "wait 864s\n" +
            "color ff8800 79\n" +
            "wait 864s\n" +
            "color ff8800 78\n" +
            "wait 864s\n" +
            "color ff8800 77\n" +
            "wait 864s\n" +
            "color ff8800 76\n" +
            "wait 864s\n" +
            "color ff8800 75\n" +
            "wait 864s\n" +
            "color ff8800 74\n" +
            "wait 864s\n" +
            "color ff8800 73\n" +
            "wait 864s\n" +
            "color ff8800 72\n" +
            "wait 864s\n" +
            "color ff8800 71\n" +
            "wait 864s\n" +
            "color ff8800 70\n" +
            "wait 864s\n" +
            "color ff8800 69\n" +
            "wait 864s\n" +
            "color ff8800 68\n" +
            "wait 864s\n" +
            "color ff8800 67\n" +
            "wait 864s\n" +
            "color ff8800 66\n" +
            "wait 864s\n" +
            "color ff8800 65\n" +
            "wait 864s\n" +
            "color ff8800 64\n" +
            "wait 864s\n" +
            "color ff8800 63\n" +
            "wait 864s\n" +
            "color ff8800 62\n" +
            "wait 864s\n" +
            "color ff8800 61\n" +
            "wait 864s\n" +
            "color ff8800 60\n" +
            "wait 864s\n" +
            "color ff8800 59\n" +
            "wait 864s\n" +
            "color ff8800 58\n" +
            "wait 864s\n" +
            "color ff8800 57\n" +
            "wait 864s\n" +
            "color ff8800 56\n" +
            "wait 864s\n" +
            "color ff8800 55\n" +
            "wait 864s\n" +
            "color ff8800 54\n" +
            "wait 864s\n" +
            "color ff8800 53\n" +
            "wait 864s\n" +
            "color ff8800 52\n" +
            "wait 864s\n" +
            "color ff8800 51\n" +
            "wait 864s\n" +
            "color ff8800 50\n" +
            "wait 864s\n" +
            "color ff8800 49\n" +
            "wait 864s\n" +
            "color ff8800 48\n" +
            "wait 864s\n" +
            "color ff8800 47\n" +
            "wait 864s\n" +
            "color ff8800 46\n" +
            "wait 864s\n" +
            "color ff8800 45\n" +
            "wait 864s\n" +
            "color ff8800 44\n" +
            "wait 864s\n" +
            "color ff8800 43\n" +
            "wait 864s\n" +
            "color ff8800 42\n" +
            "wait 864s\n" +
            "color ff8800 41\n" +
            "wait 864s\n" +
            "color ff8800 40\n" +
            "wait 864s\n" +
            "color ff8800 39\n" +
            "wait 864s\n" +
            "color ff8800 38\n" +
            "wait 864s\n" +
            "color ff8800 37\n" +
            "wait 864s\n" +
            "color ff8800 36\n" +
            "wait 864s\n" +
            "color ff8800 35\n" +
            "wait 864s\n" +
            "color ff8800 34\n" +
            "wait 864s\n" +
            "color ff8800 33\n" +
            "wait 864s\n" +
            "color ff8800 32\n" +
            "wait 864s\n" +
            "color ff8800 31\n" +
            "wait 864s\n" +
            "color ff8800 30\n" +
            "wait 864s\n" +
            "color ff8800 29\n" +
            "wait 864s\n" +
            "color ff8800 28\n" +
            "wait 864s\n" +
            "color ff8800 27\n" +
            "wait 864s\n" +
            "color ff8800 26\n" +
            "wait 864s\n" +
            "color ff8800 25\n" +
            "wait 864s\n" +
            "color ff8800 24\n" +
            "wait 864s\n" +
            "color ff8800 23\n" +
            "wait 864s\n" +
            "color ff8800 22\n" +
            "wait 864s\n" +
            "color ff8800 21\n" +
            "wait 864s\n" +
            "color ff8800 20\n" +
            "wait 864s\n" +
            "color ff8800 19\n" +
            "wait 864s\n" +
            "color ff8800 18\n" +
            "wait 864s\n" +
            "color ff8800 17\n" +
            "wait 864s\n" +
            "color ff8800 16\n" +
            "wait 864s\n" +
            "color ff8800 15\n" +
            "wait 864s\n" +
            "color ff8800 14\n" +
            "wait 864s\n" +
            "color ff8800 13\n" +
            "wait 864s\n" +
            "color ff8800 12\n" +
            "wait 864s\n" +
            "color ff8800 11\n" +
            "wait 864s\n" +
            "color ff8800 10\n" +
            "wait 864s\n" +
            "color ff8800 9\n" +
            "wait 864s\n" +
            "color ff8800 8\n" +
            "wait 864s\n" +
            "color ff8800 7\n" +
            "wait 864s\n" +
            "color ff8800 6\n" +
            "wait 864s\n" +
            "color ff8800 5\n" +
            "wait 864s\n" +
            "color ff8800 4\n" +
            "wait 864s\n" +
            "color ff8800 3\n" +
            "wait 864s\n" +
            "color ff8800 2\n" +
            "wait 864s\n" +
            "color ff8800 1\n" +
            "wait 864s\n" +
            "off\n"),
        Vector("whiteToOff100s", null, true, 50, null, 100, "fade white 50->off over 1m40s",
            "# fade white 50->off over 1m40s\n" +
            "white 50\n" +
            "wait 2s\n" +
            "white 49\n" +
            "wait 2s\n" +
            "white 48\n" +
            "wait 2s\n" +
            "white 47\n" +
            "wait 2s\n" +
            "white 46\n" +
            "wait 2s\n" +
            "white 45\n" +
            "wait 2s\n" +
            "white 44\n" +
            "wait 2s\n" +
            "white 43\n" +
            "wait 2s\n" +
            "white 42\n" +
            "wait 2s\n" +
            "white 41\n" +
            "wait 2s\n" +
            "white 40\n" +
            "wait 2s\n" +
            "white 39\n" +
            "wait 2s\n" +
            "white 38\n" +
            "wait 2s\n" +
            "white 37\n" +
            "wait 2s\n" +
            "white 36\n" +
            "wait 2s\n" +
            "white 35\n" +
            "wait 2s\n" +
            "white 34\n" +
            "wait 2s\n" +
            "white 33\n" +
            "wait 2s\n" +
            "white 32\n" +
            "wait 2s\n" +
            "white 31\n" +
            "wait 2s\n" +
            "white 30\n" +
            "wait 2s\n" +
            "white 29\n" +
            "wait 2s\n" +
            "white 28\n" +
            "wait 2s\n" +
            "white 27\n" +
            "wait 2s\n" +
            "white 26\n" +
            "wait 2s\n" +
            "white 25\n" +
            "wait 2s\n" +
            "white 24\n" +
            "wait 2s\n" +
            "white 23\n" +
            "wait 2s\n" +
            "white 22\n" +
            "wait 2s\n" +
            "white 21\n" +
            "wait 2s\n" +
            "white 20\n" +
            "wait 2s\n" +
            "white 19\n" +
            "wait 2s\n" +
            "white 18\n" +
            "wait 2s\n" +
            "white 17\n" +
            "wait 2s\n" +
            "white 16\n" +
            "wait 2s\n" +
            "white 15\n" +
            "wait 2s\n" +
            "white 14\n" +
            "wait 2s\n" +
            "white 13\n" +
            "wait 2s\n" +
            "white 12\n" +
            "wait 2s\n" +
            "white 11\n" +
            "wait 2s\n" +
            "white 10\n" +
            "wait 2s\n" +
            "white 9\n" +
            "wait 2s\n" +
            "white 8\n" +
            "wait 2s\n" +
            "white 7\n" +
            "wait 2s\n" +
            "white 6\n" +
            "wait 2s\n" +
            "white 5\n" +
            "wait 2s\n" +
            "white 4\n" +
            "wait 2s\n" +
            "white 3\n" +
            "wait 2s\n" +
            "white 2\n" +
            "wait 2s\n" +
            "white 1\n" +
            "wait 2s\n" +
            "off\n"),
        Vector("colourDown", "#00ff00", false, 80, 20, 60, "fade 00ff00 80->20 over 1m",
            "# fade 00ff00 80->20 over 1m\n" +
            "color 00ff00 80\n" +
            "wait 2.069s\n" +
            "color 00ff00 78\n" +
            "wait 2.069s\n" +
            "color 00ff00 76\n" +
            "wait 2.069s\n" +
            "color 00ff00 74\n" +
            "wait 2.069s\n" +
            "color 00ff00 72\n" +
            "wait 2.069s\n" +
            "color 00ff00 70\n" +
            "wait 2.069s\n" +
            "color 00ff00 68\n" +
            "wait 2.069s\n" +
            "color 00ff00 66\n" +
            "wait 2.069s\n" +
            "color 00ff00 63\n" +
            "wait 2.069s\n" +
            "color 00ff00 61\n" +
            "wait 2.069s\n" +
            "color 00ff00 59\n" +
            "wait 2.069s\n" +
            "color 00ff00 57\n" +
            "wait 2.069s\n" +
            "color 00ff00 55\n" +
            "wait 2.069s\n" +
            "color 00ff00 53\n" +
            "wait 2.069s\n" +
            "color 00ff00 51\n" +
            "wait 2.069s\n" +
            "color 00ff00 49\n" +
            "wait 2.069s\n" +
            "color 00ff00 47\n" +
            "wait 2.069s\n" +
            "color 00ff00 45\n" +
            "wait 2.069s\n" +
            "color 00ff00 43\n" +
            "wait 2.069s\n" +
            "color 00ff00 41\n" +
            "wait 2.069s\n" +
            "color 00ff00 39\n" +
            "wait 2.069s\n" +
            "color 00ff00 37\n" +
            "wait 2.069s\n" +
            "color 00ff00 34\n" +
            "wait 2.069s\n" +
            "color 00ff00 32\n" +
            "wait 2.069s\n" +
            "color 00ff00 30\n" +
            "wait 2.069s\n" +
            "color 00ff00 28\n" +
            "wait 2.069s\n" +
            "color 00ff00 26\n" +
            "wait 2.069s\n" +
            "color 00ff00 24\n" +
            "wait 2.069s\n" +
            "color 00ff00 22\n" +
            "wait 2.069s\n" +
            "color 00ff00 20\n"),
        Vector("colourUp", "00ff00", false, 10, 90, 60, "fade 00ff00 10->90 over 1m",
            "# fade 00ff00 10->90 over 1m\n" +
            "color 00ff00 10\n" +
            "wait 2.069s\n" +
            "color 00ff00 13\n" +
            "wait 2.069s\n" +
            "color 00ff00 16\n" +
            "wait 2.069s\n" +
            "color 00ff00 18\n" +
            "wait 2.069s\n" +
            "color 00ff00 21\n" +
            "wait 2.069s\n" +
            "color 00ff00 24\n" +
            "wait 2.069s\n" +
            "color 00ff00 27\n" +
            "wait 2.069s\n" +
            "color 00ff00 29\n" +
            "wait 2.069s\n" +
            "color 00ff00 32\n" +
            "wait 2.069s\n" +
            "color 00ff00 35\n" +
            "wait 2.069s\n" +
            "color 00ff00 38\n" +
            "wait 2.069s\n" +
            "color 00ff00 40\n" +
            "wait 2.069s\n" +
            "color 00ff00 43\n" +
            "wait 2.069s\n" +
            "color 00ff00 46\n" +
            "wait 2.069s\n" +
            "color 00ff00 49\n" +
            "wait 2.069s\n" +
            "color 00ff00 51\n" +
            "wait 2.069s\n" +
            "color 00ff00 54\n" +
            "wait 2.069s\n" +
            "color 00ff00 57\n" +
            "wait 2.069s\n" +
            "color 00ff00 60\n" +
            "wait 2.069s\n" +
            "color 00ff00 62\n" +
            "wait 2.069s\n" +
            "color 00ff00 65\n" +
            "wait 2.069s\n" +
            "color 00ff00 68\n" +
            "wait 2.069s\n" +
            "color 00ff00 71\n" +
            "wait 2.069s\n" +
            "color 00ff00 73\n" +
            "wait 2.069s\n" +
            "color 00ff00 76\n" +
            "wait 2.069s\n" +
            "color 00ff00 79\n" +
            "wait 2.069s\n" +
            "color 00ff00 82\n" +
            "wait 2.069s\n" +
            "color 00ff00 84\n" +
            "wait 2.069s\n" +
            "color 00ff00 87\n" +
            "wait 2.069s\n" +
            "color 00ff00 90\n"),
        Vector("whiteUp", null, true, 10, 90, 300, "fade white 10->90 over 5m",
            "# fade white 10->90 over 5m\n" +
            "white 10\n" +
            "wait 3.75s\n" +
            "white 11\n" +
            "wait 3.75s\n" +
            "white 12\n" +
            "wait 3.75s\n" +
            "white 13\n" +
            "wait 3.75s\n" +
            "white 14\n" +
            "wait 3.75s\n" +
            "white 15\n" +
            "wait 3.75s\n" +
            "white 16\n" +
            "wait 3.75s\n" +
            "white 17\n" +
            "wait 3.75s\n" +
            "white 18\n" +
            "wait 3.75s\n" +
            "white 19\n" +
            "wait 3.75s\n" +
            "white 20\n" +
            "wait 3.75s\n" +
            "white 21\n" +
            "wait 3.75s\n" +
            "white 22\n" +
            "wait 3.75s\n" +
            "white 23\n" +
            "wait 3.75s\n" +
            "white 24\n" +
            "wait 3.75s\n" +
            "white 25\n" +
            "wait 3.75s\n" +
            "white 26\n" +
            "wait 3.75s\n" +
            "white 27\n" +
            "wait 3.75s\n" +
            "white 28\n" +
            "wait 3.75s\n" +
            "white 29\n" +
            "wait 3.75s\n" +
            "white 30\n" +
            "wait 3.75s\n" +
            "white 31\n" +
            "wait 3.75s\n" +
            "white 32\n" +
            "wait 3.75s\n" +
            "white 33\n" +
            "wait 3.75s\n" +
            "white 34\n" +
            "wait 3.75s\n" +
            "white 35\n" +
            "wait 3.75s\n" +
            "white 36\n" +
            "wait 3.75s\n" +
            "white 37\n" +
            "wait 3.75s\n" +
            "white 38\n" +
            "wait 3.75s\n" +
            "white 39\n" +
            "wait 3.75s\n" +
            "white 40\n" +
            "wait 3.75s\n" +
            "white 41\n" +
            "wait 3.75s\n" +
            "white 42\n" +
            "wait 3.75s\n" +
            "white 43\n" +
            "wait 3.75s\n" +
            "white 44\n" +
            "wait 3.75s\n" +
            "white 45\n" +
            "wait 3.75s\n" +
            "white 46\n" +
            "wait 3.75s\n" +
            "white 47\n" +
            "wait 3.75s\n" +
            "white 48\n" +
            "wait 3.75s\n" +
            "white 49\n" +
            "wait 3.75s\n" +
            "white 50\n" +
            "wait 3.75s\n" +
            "white 51\n" +
            "wait 3.75s\n" +
            "white 52\n" +
            "wait 3.75s\n" +
            "white 53\n" +
            "wait 3.75s\n" +
            "white 54\n" +
            "wait 3.75s\n" +
            "white 55\n" +
            "wait 3.75s\n" +
            "white 56\n" +
            "wait 3.75s\n" +
            "white 57\n" +
            "wait 3.75s\n" +
            "white 58\n" +
            "wait 3.75s\n" +
            "white 59\n" +
            "wait 3.75s\n" +
            "white 60\n" +
            "wait 3.75s\n" +
            "white 61\n" +
            "wait 3.75s\n" +
            "white 62\n" +
            "wait 3.75s\n" +
            "white 63\n" +
            "wait 3.75s\n" +
            "white 64\n" +
            "wait 3.75s\n" +
            "white 65\n" +
            "wait 3.75s\n" +
            "white 66\n" +
            "wait 3.75s\n" +
            "white 67\n" +
            "wait 3.75s\n" +
            "white 68\n" +
            "wait 3.75s\n" +
            "white 69\n" +
            "wait 3.75s\n" +
            "white 70\n" +
            "wait 3.75s\n" +
            "white 71\n" +
            "wait 3.75s\n" +
            "white 72\n" +
            "wait 3.75s\n" +
            "white 73\n" +
            "wait 3.75s\n" +
            "white 74\n" +
            "wait 3.75s\n" +
            "white 75\n" +
            "wait 3.75s\n" +
            "white 76\n" +
            "wait 3.75s\n" +
            "white 77\n" +
            "wait 3.75s\n" +
            "white 78\n" +
            "wait 3.75s\n" +
            "white 79\n" +
            "wait 3.75s\n" +
            "white 80\n" +
            "wait 3.75s\n" +
            "white 81\n" +
            "wait 3.75s\n" +
            "white 82\n" +
            "wait 3.75s\n" +
            "white 83\n" +
            "wait 3.75s\n" +
            "white 84\n" +
            "wait 3.75s\n" +
            "white 85\n" +
            "wait 3.75s\n" +
            "white 86\n" +
            "wait 3.75s\n" +
            "white 87\n" +
            "wait 3.75s\n" +
            "white 88\n" +
            "wait 3.75s\n" +
            "white 89\n" +
            "wait 3.75s\n" +
            "white 90\n"),
        Vector("veryShortOneSecond", "ff0000", false, 100, null, 1, "fade ff0000 100->off over 1s",
            "# fade ff0000 100->off over 1s\n" +
            "color ff0000 1\n" +
            "wait 1s\n" +
            "off\n"),
        Vector("veryShortThreeSeconds", "ff0000", false, 100, null, 3, "fade ff0000 100->off over 3s",
            "# fade ff0000 100->off over 3s\n" +
            "color ff0000 1\n" +
            "wait 3s\n" +
            "off\n"),
        Vector("veryShortFiveSeconds", "ff0000", false, 100, null, 5, "fade ff0000 100->off over 5s",
            "# fade ff0000 100->off over 5s\n" +
            "color ff0000 100\n" +
            "wait 2.5s\n" +
            "color ff0000 1\n" +
            "wait 2.5s\n" +
            "off\n"),
        Vector("twentySeconds", "ff8800", false, 100, null, 20, "fade ff8800 100->off over 20s",
            "# fade ff8800 100->off over 20s\n" +
            "color ff8800 100\n" +
            "wait 2s\n" +
            "color ff8800 89\n" +
            "wait 2s\n" +
            "color ff8800 78\n" +
            "wait 2s\n" +
            "color ff8800 67\n" +
            "wait 2s\n" +
            "color ff8800 56\n" +
            "wait 2s\n" +
            "color ff8800 45\n" +
            "wait 2s\n" +
            "color ff8800 34\n" +
            "wait 2s\n" +
            "color ff8800 23\n" +
            "wait 2s\n" +
            "color ff8800 12\n" +
            "wait 2s\n" +
            "color ff8800 1\n" +
            "wait 2s\n" +
            "off\n"),
        Vector("sameLevel", "ff0000", false, 40, 40, 60, "fade ff0000 40->40 over 1m",
            "# fade ff0000 40->40 over 1m\n" +
            "color ff0000 40\n"),
        Vector("fromOneToOff", "0000ff", false, 1, null, 30, "fade 0000ff 1->off over 30s",
            "# fade 0000ff 1->off over 30s\n" +
            "color 0000ff 1\n" +
            "wait 30s\n" +
            "off\n"),
        Vector("fractionalWaits", "0000ff", false, 20, 14, 100, "fade 0000ff 20->14 over 1m40s",
            "# fade 0000ff 20->14 over 1m40s\n" +
            "color 0000ff 20\n" +
            "wait 16.667s\n" +
            "color 0000ff 19\n" +
            "wait 16.667s\n" +
            "color 0000ff 18\n" +
            "wait 16.667s\n" +
            "color 0000ff 17\n" +
            "wait 16.667s\n" +
            "color 0000ff 16\n" +
            "wait 16.667s\n" +
            "color 0000ff 15\n" +
            "wait 16.667s\n" +
            "color 0000ff 14\n"),
        Vector("thirdsToOff", "0000ff", false, 10, null, 7, "fade 0000ff 10->off over 7s",
            "# fade 0000ff 10->off over 7s\n" +
            "color 0000ff 10\n" +
            "wait 2.333s\n" +
            "color 0000ff 6\n" +
            "wait 2.333s\n" +
            "color 0000ff 1\n" +
            "wait 2.333s\n" +
            "off\n"),
        Vector("oneStepToTarget", "0000ff", false, 60, 30, 3, "fade 0000ff 60->30 over 3s",
            "# fade 0000ff 60->30 over 3s\n" +
            "color 0000ff 30\n"),
    )
}
