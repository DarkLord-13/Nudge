package com.example.nudge.security;

import com.example.nudge.security.CryptoService;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CryptoServiceTest {
	@Test
	void encryptsAndDecryptsNotificationContent() {
		byte[] key = new byte[32];
		java.util.Arrays.fill(key, (byte) 7);
		CryptoService crypto = new CryptoService(1, Base64.getEncoder().encodeToString(key),
				"01234567890123456789012345678901");
		String secret = "one-time-password 123456";
		byte[] encrypted = crypto.encrypt(secret);
		assertNotEquals(secret, new String(encrypted));
		assertEquals(secret, crypto.decrypt(encrypted));
		assertArrayEquals(crypto.recipientHash("person@example.com"),
				crypto.recipientHash("person@example.com"));
		encrypted[encrypted.length - 1] ^= 1;
		assertThrows(IllegalStateException.class, () -> crypto.decrypt(encrypted));
	}
}
