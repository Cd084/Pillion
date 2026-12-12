package ca.pillion.buddies

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import ca.pillion.data.GroupRoute
import ca.pillion.data.NextStop
import ca.pillion.data.RouteStop
import java.io.File

/**
 * Opening a group's shared route in the user's own maps app: Google Maps
 * (with the stops, from where the user is), or any app that opens GPX files
 * (OsmAnd, Organic Maps, Locus...) with the exact route line.
 */
object RouteOpen {
    /** Google Maps takes at most this many stops between start and end. */
    private const val MAX_WAYPOINTS = 9

    /** The stops still to go: from [next] (the next stop ahead) when the user is
     *  on the route, otherwise all of them. */
    fun remaining(r: GroupRoute, next: NextStop?): List<RouteStop> {
        next ?: return r.stops
        val i = r.stops.indexOfFirst { it.lat == next.lat && it.lon == next.lon && it.name == next.name }
        return if (i < 0) r.stops else r.stops.drop(i)
    }

    /** Google Maps directions from here through the stops still to go (the
     *  next 9 in between, then the end). */
    fun googleMaps(ctx: Context, r: GroupRoute, next: NextStop?): Boolean {
        val left = remaining(r, next)
        if (left.isEmpty()) return false
        val ll = { s: RouteStop -> "${s.lat},${s.lon}" }
        val dest = left.last()
        val mid = left.dropLast(1).take(MAX_WAYPOINTS)
        val url = "https://www.google.com/maps/dir/?api=1&travelmode=driving&destination=${ll(dest)}" +
            (if (mid.isNotEmpty()) "&waypoints=" + Uri.encode(mid.joinToString("|") { ll(it) }) else "")
        return open(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    /** The route as a GPX file, for OsmAnd and other maps apps. */
    fun gpx(ctx: Context, r: GroupRoute, group: String): Boolean {
        val dir = File(ctx.cacheDir, "routes").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val safe = (r.name ?: group).replace(Regex("[^A-Za-z0-9 _-]"), "_").trim().take(60).ifEmpty { "route" }
        val f = File(dir, "$safe.gpx")
        f.writeText(toGpx(r.name ?: group, r))
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/gpx+xml")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return open(ctx, Intent.createChooser(view, "Open the route with"))
    }

    private fun open(ctx: Context, i: Intent): Boolean = try {
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
    } catch (_: ActivityNotFoundException) { false }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    fun toGpx(name: String, r: GroupRoute): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<gpx version=\"1.1\" creator=\"Pillion\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        append("<metadata><name>${esc(name)}</name></metadata>\n")
        r.stops.forEach { append("<wpt lat=\"${it.lat}\" lon=\"${it.lon}\"><name>${esc(it.name)}</name></wpt>\n") }
        append("<rte><name>${esc(name)}</name>\n")
        r.stops.forEach { append("<rtept lat=\"${it.lat}\" lon=\"${it.lon}\"><name>${esc(it.name)}</name></rtept>\n") }
        append("</rte>\n")
        if (r.line.size >= 2) {
            append("<trk><name>${esc(name)}</name><trkseg>\n")
            r.line.forEach { append("<trkpt lat=\"${it[0]}\" lon=\"${it[1]}\"/>\n") }
            append("</trkseg></trk>\n")
        }
        append("</gpx>\n")
    }
}
