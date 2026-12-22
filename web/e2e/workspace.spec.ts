import { expect, test } from "@playwright/test";

function silentWav(seconds = 2): Buffer {
  const rate = 16000;
  const data = seconds * rate * 2;
  const wav = Buffer.alloc(44 + data);
  wav.write("RIFF", 0);
  wav.writeUInt32LE(36 + data, 4);
  wav.write("WAVEfmt ", 8);
  wav.writeUInt32LE(16, 16);
  wav.writeUInt16LE(1, 20);
  wav.writeUInt16LE(1, 22);
  wav.writeUInt32LE(rate, 24);
  wav.writeUInt32LE(rate * 2, 28);
  wav.writeUInt16LE(2, 32);
  wav.writeUInt16LE(16, 34);
  wav.write("data", 36);
  wav.writeUInt32LE(data, 40);
  return wav;
}

test("the page loads with the service available", async ({ page }) => {
  await page.goto("/");
  await expect(page.getByRole("heading", { name: "Transkriberit", level: 1 })).toBeVisible();
  await expect(page.locator(".kapabilitet-varsel")).toHaveCount(0);
  await expect(page.getByRole("button", { name: "Generer" })).toBeEnabled();
});

test("an uploaded file is transcribed and summarised", async ({ page }) => {
  await page.goto("/");
  await page.getByRole("button", { name: "Avansert" }).click();
  await page.getByRole("checkbox", { name: /Jeg bekrefter/ }).check();
  await page.getByRole("combobox", { name: "Lydkilde" }).selectOption("batch");

  await page.locator('input[type="file"]').setInputFiles({ name: "møte.wav", mimeType: "audio/wav", buffer: silentWav() });
  const transcript = page.locator("#panel-batch");
  await expect(transcript).toContainText("Hei verden.", { timeout: 30_000 });
  await expect(transcript).toContainText("1 talere");

  await page.getByRole("button", { name: "Generer" }).click();
  await expect(page.locator(".live-referat-body")).toContainText("Referat.", { timeout: 30_000 });
});
