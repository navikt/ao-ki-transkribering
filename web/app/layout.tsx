import type { Metadata } from "next";
import "./legacy.css";

export const metadata: Metadata = {
  title: "Transkriberit",
};

export default function RootLayout({ children }: { children: React.ReactNode }) {
  return (
    <html lang="nb">
      <body data-view="simple">{children}</body>
    </html>
  );
}
