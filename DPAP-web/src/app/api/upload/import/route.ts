/**
 * Bulk-import upload proxy (BRD bulk import). The symmetric counterpart to the
 * export download proxy: a Route Handler, NOT a Server Action, so the workbook
 * is not capped by the 1 MB Server Action body limit — a real district workbook
 * (thousands of interviews) is several MB. It re-verifies the session +
 * `import:submissions` authorization server-side, forwards the multipart file
 * to the backend `POST /submissions/import` with the bearer token (the httpOnly
 * cookie can't reach a client-side fetch), and returns the backend's
 * per-interview `ImportResult` JSON. The backend is the real authority — it
 * re-validates and creates the submissions. Runs in production (not a mock).
 */

import { NextResponse, type NextRequest } from "next/server";
import { connection } from "next/server";
import { appConfig } from "@/config/app.config";
import { getActiveSession } from "@/lib/auth/session";
import { can } from "@/lib/auth/permissions";

export async function POST(request: NextRequest) {
  await connection();

  const session = await getActiveSession();
  if (!session) {
    return NextResponse.json({ message: "Authentication required", code: "UNAUTHORIZED" }, { status: 401 });
  }
  if (!can(session.user.role, "import:submissions")) {
    return NextResponse.json({ message: "Insufficient permissions", code: "FORBIDDEN" }, { status: 403 });
  }

  let incoming: FormData;
  try {
    incoming = await request.formData();
  } catch {
    return NextResponse.json({ message: "Invalid upload", code: "VALIDATION" }, { status: 400 });
  }
  const file = incoming.get("file");
  if (!(file instanceof File) || file.size === 0) {
    return NextResponse.json({ message: "No file", code: "NO_FILE" }, { status: 400 });
  }

  const body = new FormData();
  body.set("file", file, file.name || "import.xlsx");

  const base = appConfig.api.baseUrl.replace(/\/$/, "");
  let upstream: Response;
  try {
    upstream = await fetch(`${base}/submissions/import`, {
      method: "POST",
      headers: { Authorization: `Bearer ${session.apiToken}` },
      body,
      cache: "no-store",
    });
  } catch {
    return NextResponse.json({ message: "Upstream error", code: "ERROR" }, { status: 502 });
  }

  if (!upstream.ok) {
    // Surface the backend's status (e.g. 413 for an over-limit workbook) so the
    // client can show an accurate message.
    const text = await upstream.text().catch(() => "");
    return new NextResponse(text || JSON.stringify({ message: "Import failed", code: "ERROR" }), {
      status: upstream.status,
      headers: { "Content-Type": upstream.headers.get("Content-Type") ?? "application/json" },
    });
  }

  const result = await upstream.json();
  return NextResponse.json(result);
}
