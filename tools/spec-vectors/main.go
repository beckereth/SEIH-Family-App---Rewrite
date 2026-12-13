// Reference implementation of the SEIH Family v2 crypto/derivation rules (spec/01-protocol.md) and the generator of the
// published TEST VECTORS. Uses only a public, all-test secret, never a real family secret.
//
//	go run ./tools/spec-vectors
//
// Both Android apps must reproduce every value printed here in their unit tests.
package main

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"fmt"
)

// hkdf is RFC 5869 HKDF-SHA256 with an empty (all-zero, 32 byte) salt.
func hkdf(secret []byte, info string, n int) []byte {
	salt := make([]byte, 32)
	ext := hmac.New(sha256.New, salt)
	ext.Write(secret)
	prk := ext.Sum(nil)
	var out, t []byte
	for i := byte(1); len(out) < n; i++ {
		m := hmac.New(sha256.New, prk)
		m.Write(t)
		m.Write([]byte(info))
		m.Write([]byte{i})
		t = m.Sum(nil)
		out = append(out, t...)
	}
	return out[:n]
}

func main() {
	secret := make([]byte, 32)
	for i := range secret {
		secret[i] = byte(i)
	}
	fmt.Println("TEST family secret (hex)      :", hex.EncodeToString(secret))
	fmt.Println("TEST family secret (b64url)   :", base64.RawURLEncoding.EncodeToString(secret))

	channel := hex.EncodeToString(hkdf(secret, "seih/v2/channel", 8))
	fmt.Println("channel (16 hex)              :", channel)
	fmt.Println("parent topic                  : wearbro-parent-" + channel)
	fmt.Println("ping topic                    : wearbro-ping-" + channel)
	fmt.Println("watch topic (watch-a1b2c3)    : wearbro-watch-" + channel + "-a1b2c3")

	key := hkdf(secret, "seih/v2/key/envelope", 32)
	fmt.Println("envelope key (hex)            :", hex.EncodeToString(key))

	// Envelope encryption vector with a FIXED iv (real code uses a random 12-byte iv per message).
	iv := []byte{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11}
	typ, from, ts := "LOC", "watch-a1b2c3", int64(1797201975368)
	aad := fmt.Sprintf("seih2|%s|%s|%d", typ, from, ts)
	plain := `{"lat":39.5,"lng":-105,"acc":12.5,"fixTs":1797201974000,"bat":87,"chg":false,"src":"PING","fix":"FRESH"}`
	block, _ := aes.NewCipher(key)
	gcm, _ := cipher.NewGCM(block)
	ct := gcm.Seal(nil, iv, []byte(plain), []byte(aad))
	fmt.Println("AAD                           :", aad)
	fmt.Println("plaintext                     :", plain)
	fmt.Println("iv (b64 std)                  :", base64.StdEncoding.EncodeToString(iv))
	fmt.Println("ct||tag (b64 std)             :", base64.StdEncoding.EncodeToString(ct))

	// Relay request signature vector.
	hmacKey, appID, tsStr, nonce := "test-hmac-key", "net.seih.family.watch", "1797201975368", "00112233445566778899aabbccddeeff"
	body := `{"targetTopics":["wearbro-parent-` + channel + `"],"envelope":{"v":2}}`
	bh := sha256.Sum256([]byte(body))
	signStr := appID + ":" + tsStr + ":" + nonce + ":" + hex.EncodeToString(bh[:])
	m := hmac.New(sha256.New, []byte(hmacKey))
	m.Write([]byte(signStr))
	fmt.Println("relay body                    :", body)
	fmt.Println("relay sign string             :", signStr)
	fmt.Println("relay X-WearBro-Signature     :", hex.EncodeToString(m.Sum(nil)))
}
