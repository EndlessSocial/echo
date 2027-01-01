package social.endless.echo.mobile

// Port of src/utils/pseudonym.ts. The word lists and their order, including repeated words,
// must stay identical or the same author gets a different name on Android than on the web.
private val first = (
    "bright silent wild brave calm swift clever lucky bold gentle " +
    "daring eager frosty golden happy jolly kind lively merry noble " +
    "proud quick rusty sunny vivid witty young zesty elegant fierce " +
    "glowing humble icy jagged keen light mighty neat oak peach " +
    "quiet royal shiny tidy urban vital warm yearly zany azure"
).split(' ')

private val second = (
    "amber berry cedar dawn ember feather grove harbor isle jungle " +
    "lagoon meadow nest oasis prairie quarry ridge stream trail valley " +
    "willow yonder zephyr canyon delta fjord garden harvest island jade " +
    "knoll lagoon marsh nectar orchard petal quartz river summit tundra " +
    "upland vista water xylem yarrow zenith bridge camp dune field"
).split(' ')

private val third = (
    "sparrow otter lynx falcon badger fox panda whale tiger dolphin " +
    "eagle heron ibis jaguar koala lemur moose narwhal owl penguin " +
    "quail rabbit salmon turtle urchin viper wolf yak zebra antelope " +
    "beaver cougar dragon egret finch gecko hyena insect kingfisher lark " +
    "manta newt orca panther quokka seal turkey urchin vulture wren"
).split(' ')

internal fun generatePseudonym(itemId: String, authorId: String): String {
    var hash = 2166136261u
    for (char in "$itemId::$authorId") {
        hash = (hash xor char.code.toUInt()) * 16777619u
    }
    fun pick(words: List<String>, seed: UInt) = words[(seed % words.size.toUInt()).toInt()]
    return pick(first, hash) + "-" + pick(second, hash shr 8) + "-" + pick(third, hash shr 16)
}
