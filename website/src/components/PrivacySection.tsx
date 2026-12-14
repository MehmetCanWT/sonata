import { ArrowUpRight, FileKey2, Lock, Radio, ShieldCheck } from "lucide-react";
import { IconSquircle } from "@/components/BrandIcons";
import {
  Accordion,
  AccordionContent,
  AccordionItem,
  AccordionTrigger,
} from "@/components/ui/accordion";
import { Button } from "@/components/ui/button";
import type { SiteStrings } from "@/i18n";
import type { ActiveUserStats } from "@/lib/stats";

interface PrivacySectionProps {
  t: SiteStrings;
  userStats?: ActiveUserStats | null;
}

export function PrivacySection({ t, userStats }: PrivacySectionProps) {
  const showLiveNumbers = Boolean(userStats !== null && userStats !== undefined && userStats.totalUsers >= 0);
  const factIcons = [
    <FileKey2 key="k" className="size-4 text-emerald-400" />,
    <Lock key="l" className="size-4 text-[#8c95ff]" />,
    <Radio key="r" className="size-4 text-foreground" />,
    <ShieldCheck key="s" className="size-4 text-emerald-400" />,
  ];

  return (
    <section
      id="privacy"
      className="border-t border-border py-20 lg:py-28"
    >
      <div className="mx-auto flex w-full max-w-6xl flex-col gap-10 px-6">
        <div className="flex flex-wrap items-end justify-between gap-4">
          <div className="flex max-w-2xl flex-col gap-3">
            <h2 className="text-3xl font-semibold tracking-tight text-foreground sm:text-5xl sm:leading-[1.06]">
              {t.privacy.heading}
            </h2>
            <p className="text-base leading-relaxed text-muted-foreground sm:text-lg">
              {t.privacy.lead}
            </p>
          </div>

          <div className="flex flex-wrap items-center gap-2.5">
            <Button variant="outline" asChild className="rounded-full">
              <a
                href="https://github.com/MehmetCanWT/sonata/blob/main/PRIVACY.md"
                target="_blank"
                rel="noopener noreferrer"
              >
                {t.privacy.readPolicyCta}
                <ArrowUpRight data-icon="inline-end" />
              </a>
            </Button>
            <Button variant="ghost" asChild className="rounded-full">
              <a
                href="https://github.com/MehmetCanWT/sonata/blob/main/TERMS.md"
                target="_blank"
                rel="noopener noreferrer"
              >
                {t.privacy.readTermsCta}
                <ArrowUpRight data-icon="inline-end" />
              </a>
            </Button>
          </div>
        </div>

        <div className="bento-card flex flex-wrap items-center justify-between gap-4 rounded-2xl px-6 py-4">
          <div className="flex items-center gap-3">
            <span className="size-2 rounded-full bg-emerald-400" aria-hidden="true" />
            <span className="text-sm font-semibold text-foreground">
              {t.privacy.liveStatsTitle}
            </span>
          </div>
          {showLiveNumbers && userStats ? (
            <div className="flex flex-wrap items-center gap-4 font-mono text-xs text-muted-foreground tabular-nums">
              <span className="font-semibold text-foreground">
                {userStats.totalUsers.toLocaleString()}
              </span>
              <span>30d: {userStats.active30d.toLocaleString()}</span>
              {userStats.byFlavor && (
                <span>
                  GMS {userStats.byFlavor.gms.toLocaleString()} · FOSS{" "}
                  {userStats.byFlavor.foss.toLocaleString()}
                </span>
              )}
            </div>
          ) : (
            <span className="font-mono text-xs text-muted-foreground">
              {t.privacy.liveStatsFallback}
            </span>
          )}
        </div>

        <div className="grid items-start gap-6 lg:grid-cols-12">
          <div className="grid min-w-0 gap-4 sm:grid-cols-2 lg:col-span-6">
            {t.privacy.facts.map((fact, idx) => (
              <div
                key={fact.title}
                className="bento-card flex min-w-0 flex-col gap-3 rounded-[22px] p-5"
              >
                <IconSquircle className="size-10 rounded-xl">
                  {factIcons[idx] ?? <ShieldCheck className="size-4" />}
                </IconSquircle>
                <div className="flex flex-col gap-1">
                  <h3 className="text-base font-semibold text-foreground">
                    {fact.title}
                  </h3>
                  <p className="text-xs leading-relaxed text-muted-foreground">
                    {fact.detail}
                  </p>
                </div>
              </div>
            ))}
          </div>

          <div className="bento-card min-w-0 rounded-[22px] p-6 lg:col-span-6">
            <h3 className="pb-2 text-lg font-semibold text-foreground">
              {t.privacy.faqTitle}
            </h3>
            <Accordion type="single" collapsible defaultValue="item-0">
              {t.privacy.faqs.map((faq, idx) => (
                <AccordionItem key={faq.question} value={`item-${idx}`}>
                  <AccordionTrigger>{faq.question}</AccordionTrigger>
                  <AccordionContent>{faq.answer}</AccordionContent>
                </AccordionItem>
              ))}
            </Accordion>
          </div>
        </div>
      </div>
    </section>
  );
}
