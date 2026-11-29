package com.lunaexplorer.app.storage.cryptomator

import android.util.Xml
import java.io.IOException
import java.io.InputStream
import org.xmlpull.v1.XmlPullParser

internal class VaultElement(val name: String, private val namespace: String, val text: String, private val elements: List<VaultElement>) {
    fun children(name: String) = elements.filter { it.name == name && it.namespace == namespace }
    fun child(name: String) = elements.firstOrNull { it.name == name && it.namespace == namespace }
}

internal fun listingXml(stream: InputStream, root: String, namespace: String, accept: (VaultElement) -> Unit) {
    val parser = Xml.newPullParser()
    parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
    parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
    parser.setInput(stream, null)
    fun next(): Int {
        val type = parser.nextToken()
        if (type == XmlPullParser.DOCDECL) throw IOException("Unexpected listing document type")
        return type
    }
    fun element(): VaultElement {
        val name = parser.name
        val ns = parser.namespace
        if (parser.depth > 20) throw IOException("Invalid vault listing")
        val children = mutableListOf<VaultElement>()
        val text = StringBuilder()
        while (true) when (next()) {
            XmlPullParser.START_TAG -> children += element()
            XmlPullParser.END_TAG -> return VaultElement(name, ns, text.toString(), children)
            XmlPullParser.ENTITY_REF, XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                text.append(parser.text ?: throw IOException("Invalid vault listing"))
                if (text.length > 128 * 1024) throw IOException("Invalid vault listing")
            }
            XmlPullParser.END_DOCUMENT -> throw IOException("Incomplete vault listing")
        }
    }
    try {
        while (next() != XmlPullParser.START_TAG) if (parser.eventType == XmlPullParser.END_DOCUMENT) throw IOException("Empty vault listing")
        if (parser.name != root || (parser.namespace != namespace && (namespace == "DAV:" || parser.namespace.isNotEmpty())))
            throw IOException("Invalid vault listing")
        val ns = parser.namespace
        while (true) when (next()) {
            XmlPullParser.START_TAG -> if (parser.namespace == ns) accept(element()) else element()
            XmlPullParser.END_TAG -> break
            XmlPullParser.END_DOCUMENT -> throw IOException("Incomplete vault listing")
        }
        while (next() != XmlPullParser.END_DOCUMENT) if (parser.eventType == XmlPullParser.START_TAG) throw IOException("Invalid vault listing")
    } catch (_: org.xmlpull.v1.XmlPullParserException) {
        throw IOException("Invalid vault listing")
    }
}
