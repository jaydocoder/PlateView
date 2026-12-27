import React, { useLayoutEffect, useRef } from "react";

type GlassProps = React.HTMLAttributes<HTMLDivElement> & {
  variant?: "frosted" | "liquid";
  strength?: "subtle" | "medium" | "strong";
};

export function GlassSurface({ variant = "frosted", strength = "medium", className = "", ...props }: GlassProps) {
  return <div className={`glass-surface glass-${variant} glass-${strength} ${className}`} {...props} />;
}

export function GlassCard(props: GlassProps) {
  return <GlassSurface {...props} className={`glass-card ${props.className || ""}`} />;
}

type ButtonProps = React.ButtonHTMLAttributes<HTMLButtonElement> & {
  tone?: "primary" | "secondary" | "ghost" | "danger";
  loading?: boolean;
};

export function GlassButton({ tone = "secondary", loading = false, disabled, children, className = "", ...props }: ButtonProps) {
  return <div><button className={`glass-button glass-button-${tone} ${className}`} disabled={disabled || loading} {...props}>
    {loading && <span className="button-spinner" aria-hidden="true" />}
    {children}
  </button></div>;
}

export function GlassInput(props: React.InputHTMLAttributes<HTMLInputElement>) {
  return <input {...props} className={`glass-input ${props.className || ""}`} />;
}

export function GlassSwitch({ checked, onChange, label }: { checked: boolean; onChange: (checked: boolean) => void; label?: string }) {
  return <button type="button" role="switch" aria-checked={checked} aria-label={label} className={`glass-switch ${checked ? "checked" : ""}`} onClick={() => onChange(!checked)}><span /></button>;
}

export function GlassSlider(props: React.InputHTMLAttributes<HTMLInputElement>) {
  return <input {...props} type="range" className={`glass-slider ${props.className || ""}`} />;
}

export function ModalFrame({ className, title, busy = false, children, onClose }: {
  className: string; title: string; busy?: boolean; children: React.ReactNode; onClose: () => void;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  useLayoutEffect(() => {
    const dialog = ref.current;
    if (!dialog) return;
    const opener = document.activeElement;
    dialog.showModal();
    dialog.querySelector<HTMLElement>(".vehicle-editor-close, .glass-dialog-heading .clear-search")?.focus({ preventScroll: true });
    return () => {
      dialog.close();
      if (opener instanceof HTMLElement && opener.isConnected) opener.focus({ preventScroll: true });
    };
  }, []);
  return <dialog ref={ref} className={`modal-frame ${className}`} aria-label={title} aria-busy={busy}
    onCancel={event => { event.preventDefault(); if (!busy) onClose(); }}
    onClick={event => { if (!busy && event.currentTarget === event.target) onClose(); }}>
    {children}
  </dialog>;
}

type GlassDialogProps = { open: boolean; title: string; children: React.ReactNode; onClose: () => void };

function GlassModal({ open, title, children, onClose, sheet = false }: GlassDialogProps & { sheet?: boolean }) {
  if (!open) return null;
  return <ModalFrame className="glass-dialog-backdrop" title={title} onClose={onClose}>
    <div className={sheet ? "glass-bottom-sheet" : "glass-dialog"}>
      {sheet && <div className="sheet-handle" aria-hidden="true" />}
      <div className="glass-dialog-heading"><h2>{title}</h2><button type="button" className="clear-search" onClick={onClose} aria-label="关闭"><span aria-hidden="true">×</span></button></div>
      {children}
    </div>
  </ModalFrame>;
}

export function GlassDialog(props: GlassDialogProps) { return <GlassModal {...props} />; }
export function GlassBottomSheet(props: GlassDialogProps) { return <GlassModal {...props} sheet />; }
