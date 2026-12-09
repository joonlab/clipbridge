package kr.joonlab.clipbridge

/**
 * 수신 서버가 바인딩할 주소를 고른다. Android 의존성이 없어 JVM 단위 테스트로 확인한다.
 *
 * Tailscale 은 100.64.0.0/10(CGNAT) 대역 주소를 준다. 그 대역의 IPv4 만 고르고,
 * 없으면 null 을 돌려준다. null 일 때 모든 인터페이스(0.0.0.0)로 여는 폴백은 두지 않는다.
 * 공용 Wi-Fi 에서 포트가 다른 기기에 보이게 되기 때문이다. 호출 쪽은 주소가 생길 때까지 기다린다.
 */
object BindAddress {

    /** 100.64.0.0/10 안의 IPv4 인가. */
    fun isTailscaleV4(host: String): Boolean {
        val parts = host.split(".")
        if (parts.size != 4) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        return nums[0] == 100 && nums[1] in 64..127
    }

    /** 후보 주소 문자열 중 첫 Tailscale 주소. 없으면 null. */
    fun pick(hosts: List<String>): String? = hosts.firstOrNull { isTailscaleV4(it) }
}
