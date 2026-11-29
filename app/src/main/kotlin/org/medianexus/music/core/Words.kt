package org.medianexus.music.core

/**
 * The words of requests and of the sign-in that can sit in front of Lidarr, **as the shared
 * library has them**: every app says these the same, so none of them is written on the
 * phone. Each is the library's own function or constant of the same name (`gate::`,
 * `lidarr::`, `requests::` in the Windows repository's `core/`), asked for when it is
 * wanted. Sentences that come with an answer (why Lidarr couldn't be reached, what a page
 * says is empty) arrive inside that answer and are not here.
 */
object Words {
    private fun say(what: String, vararg with: String): String = Core.say("requests.$what", with.toList())

    val notListed get() = say("not_listed")
    val noLongerListed get() = say("no_longer_listed")
    fun askingFor(title: String): String = say("asking_for", title)
    fun askedFor(title: String): String = say("asked", title)
    fun addingNow(name: String): String = say("adding_now", name)
    fun added(name: String): String = say("added", name)
    fun offTheList(title: String): String = say("off_the_list", title)
}
