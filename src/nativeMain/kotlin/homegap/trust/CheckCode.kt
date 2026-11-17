package homegap.trust

import homegap.identity.Keys
import homegap.provision.Trust

/**
 * The check code of a join: six words from the keys that a machine made. The install script
 * prints it on the machine, and the dashboard shows it for the keys that arrived. Equal words
 * say that the request comes from that machine.
 */
object CheckCode {
    private const val WORDS = 6
    private const val BYTE_MASK = 0xff

    fun of(keys: Trust.Keys): String {
        val hash = Keys.sha256("${keys.mesh}\n${keys.trust}\n${keys.signing}".encodeToByteArray())
        return hash.take(WORDS).joinToString(" ") { LIST[it.toInt() and BYTE_MASK] }
    }

    /** 256 short words, one for each value of a byte. */
    private val LIST = """
        acid acorn actor agent alarm album alley amber angle ankle apple april apron arch arena arrow
        atlas atom aunt autumn bacon badge baker ball banjo barn basil beach bean bear bell belt
        bench berry bird blade blanket bloom boat bone book boot bottle bowl brain bread brick bridge
        broom brush bubble bucket bunny cabin cable cactus cake camel camp canal candle canoe canyon carbon
        card cargo carpet castle cedar cello chain chair chalk cherry chess chief chimney circle city clay
        cliff clock cloud clover coast cobra cocoa coin comet copper coral corn cotton couch crane crater
        cricket crown cube curtain dawn deer delta desert diamond dolphin donkey door dragon drum duck eagle
        earth echo elbow elder ember engine falcon farm feather fence fern ferry field finger fire flag
        flame flute forest fork fossil fox frog garden garlic gate ginger glacier glove goat gold grape
        grass guitar hammer harbor hawk hazel helmet heron hill honey horse house island ivory jacket jaguar
        jelly jewel jungle kettle key kite kitten ladder lake lamp lantern laser leaf lemon lens lilac
        lion lizard lobster lotus magnet mango maple marble market meadow melon mirror monkey moon moss motor
        mountain mouse museum needle nest novel oak oasis ocean olive onion orange orbit otter owl oyster
        paddle palace panda paper parrot pasta peach pearl pebble pepper piano pigeon pillow pilot pine planet
        plum pocket pond pony potato prairie pumpkin puzzle quartz rabbit radio rain raven reef ribbon rice
        river robin rocket rose ruby saddle salmon sand scarf shadow sheep shell silver spoon tiger walnut
    """.trimIndent().split(Regex("\\s+"))
}
