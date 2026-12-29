package zed.rainxch.feed.domain.util

import zed.rainxch.feed.domain.model.FeedCandidate
import zed.rainxch.feed.domain.model.FeedInterest
import zed.rainxch.feed.domain.model.FeedMatch
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

// Compares apps by the topics and words they share. Rare words count more, and words
// that many candidates use count nothing.
object FeedMatcher {
    fun match(
        candidates: List<FeedCandidate>,
        interests: List<FeedInterest>,
    ): Map<Long, FeedMatch> {
        val terms =
            candidates.associate { (repo) ->
                repo.id to termsOf(repo.name, repo.description, repo.topics.orEmpty())
            }
        val rarity = rarityOf(terms.values)
        val index = InterestIndex(interests, rarity)
        val matches =
            terms
                .mapValues { (_, words) -> index.bestMatch(words.weighedBy(rarity)) }
                .filterValues { it.score > 0 }
        if (matches.isEmpty()) return emptyMap()

        // Raw scores depend on how well the apps are described, so the best few set the scale.
        // Only a few: one own app rarely has more real look-alikes, and chance matches must stay low.
        val scores = matches.values.map { it.score }.sortedDescending()
        val fullScore = scores[min(FULL_SCORE_RANK, scores.size) - 1]
        return matches.mapValues { (_, match) -> match.copy(score = min(1.0, match.score / fullScore)) }
    }

    private fun termsOf(
        name: String,
        description: String?,
        topics: List<String>,
    ): Map<String, Double> {
        val terms = HashMap<String, Double>()

        fun add(
            text: String,
            weight: Double,
        ) {
            WORD.findAll(text.lowercase()).forEach { match ->
                val word = match.value
                if (word !in COMMON_WORDS) terms[word] = min(MAX_TERM_WEIGHT, (terms[word] ?: 0.0) + weight)
            }
        }

        topics.filter { it !in COMMON_WORDS }.forEach { topic ->
            terms["#$topic"] = TOPIC_WEIGHT
            add(topic, TEXT_WEIGHT)
        }
        add(description.orEmpty(), TEXT_WEIGHT)
        add(name.replace(CAMEL_CASE, "$1 $2"), NAME_WEIGHT)
        return terms
    }

    private fun rarityOf(all: Collection<Map<String, Double>>): Map<String, Double> {
        val uses = HashMap<String, Int>()
        all.forEach { terms -> terms.keys.forEach { uses[it] = (uses[it] ?: 0) + 1 } }
        return uses
            .filterValues { it <= all.size * MAX_SHARE }
            .mapValues { (_, count) -> ln(all.size / (count + 1.0)) }
            .filterValues { it > 0 }
    }

    private fun Map<String, Double>.weighedBy(rarity: Map<String, Double>): Map<String, Double> {
        val weighed = HashMap<String, Double>()
        forEach { (term, weight) -> rarity[term]?.let { weighed[term] = weight * it } }
        val length = sqrt(weighed.values.sumOf { it * it })
        return weighed.mapValues { (_, weight) -> weight / length }
    }

    private class InterestIndex(
        private val interests: List<FeedInterest>,
        rarity: Map<String, Double>,
    ) {
        private val byTerm = HashMap<String, MutableList<Pair<Int, Double>>>()

        init {
            interests.forEachIndexed { index, interest ->
                val terms = termsOf(interest.name, interest.description, interest.topics).weighedBy(rarity)
                terms.forEach { (term, weight) ->
                    byTerm.getOrPut(term) { mutableListOf() } += index to weight * interest.weight
                }
            }
        }

        // The closest interest decides. Two more add a little, so an app close to several wins a tie.
        fun bestMatch(terms: Map<String, Double>): FeedMatch {
            val scores = HashMap<Int, Double>()
            terms.forEach { (term, weight) ->
                byTerm[term]?.forEach { (index, other) -> scores[index] = (scores[index] ?: 0.0) + weight * other }
            }
            val best = scores.entries.sortedByDescending { it.value }.take(COMPARED_INTERESTS)
            if (best.isEmpty()) return FeedMatch(score = 0.0, interestId = 0)
            return FeedMatch(
                score = best.first().value + OTHER_INTERESTS_WEIGHT * best.drop(1).sumOf { it.value },
                interestId = interests[best.first().key].repoId,
            )
        }
    }

    private const val TOPIC_WEIGHT = 1.2
    private const val TEXT_WEIGHT = 0.8
    private const val NAME_WEIGHT = 0.6
    private const val MAX_TERM_WEIGHT = 2.5
    private const val MAX_SHARE = 0.08
    private const val FULL_SCORE_RANK = 3
    private const val COMPARED_INTERESTS = 3
    private const val OTHER_INTERESTS_WEIGHT = 0.3

    private val WORD = Regex("[a-z0-9][a-z0-9+#]+")
    private val CAMEL_CASE = Regex("([a-z])([A-Z])")

    // Said about any app, so they match everything a little.
    private val COMMON_WORDS =
        (
            "an and the of for to in on with your you is are it its by from as at or that this be can all any not no " +
                "app apps application applications android windows linux macos mac ios desktop mobile client tool " +
                "open source free simple easy fast modern based using use"
        ).split(" ").toSet()
}
