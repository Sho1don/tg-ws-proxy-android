package io.sholdon.tgwsproxy.core

class Balancer {
    private var domains: List<String> = emptyList()
    private val dcToDomain = HashMap<Int, String>()

    @Synchronized
    fun updateDomainsList(list: List<String>) {
        if (domains.groupingBy { it }.eachCount() == list.groupingBy { it }.eachCount()) return
        domains = list.toList()
        for (dc in listOf(1, 2, 3, 4, 5, 203)) {
            if (domains.isNotEmpty()) dcToDomain[dc] = domains.random()
        }
    }

    @Synchronized
    fun updateDomainForDc(dc: Int, domain: String): Boolean {
        if (dcToDomain[dc] == domain) return false
        dcToDomain[dc] = domain
        return true
    }

    @Synchronized
    fun getDomainsForDc(dc: Int): List<String> {
        val result = ArrayList<String>()
        val current = dcToDomain[dc]
        if (current != null) result.add(current)
        val rest = domains.filter { it != current }.shuffled()
        result.addAll(rest)
        return result
    }

}

val balancer = Balancer()
