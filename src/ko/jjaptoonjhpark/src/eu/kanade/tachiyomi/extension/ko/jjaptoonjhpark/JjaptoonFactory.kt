package eu.kanade.tachiyomi.extension.ko.jjaptoonjhpark

import eu.kanade.tachiyomi.source.SourceFactory

class JjaptoonFactory : SourceFactory {
    override fun createSources() = listOf(Jjaptoon())
}
