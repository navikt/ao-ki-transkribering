import { headers } from "next/headers";
import { redirect } from "next/navigation";
import { Workspace } from "@/components/Workspace";
import { passwordRequired } from "@/lib/server/proxy";

export const dynamic = "force-dynamic";

export default async function Page() {
  if (await passwordRequired(await headers())) redirect("/login");
  return <Workspace />;
}
