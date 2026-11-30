import { useState } from 'react';
import { useInput, useTranslate, type InputProps } from 'ra-core';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Check, X } from 'lucide-react';
import { REGEX_MESSAGES, regexCompiles, regexIssue } from './regexCompiles';

interface RegexInputProps extends InputProps {
  label?: string;
  help?: string;
}

/** Regex pattern field with a live sample tester below it.
 *  Form value is the pattern string. Sample text is local-only (not persisted). */
export function RegexInput({ label, help, validate, ...inputProps }: RegexInputProps) {
  const own = validate ? (Array.isArray(validate) ? validate : [validate]) : [];
  const translate = useTranslate();
  const { id, field, fieldState, formState, isRequired } = useInput({ ...inputProps, validate: [...own, regexCompiles] });
  const [sample, setSample] = useState('');
  const pattern = typeof field.value === 'string' ? field.value : '';

  // The same check Save applies, so a pattern Save refuses always shows why, in the admin's language.
  const compileError = pattern ? regexIssue(pattern) : null;
  const reason = compileError
    ? compileError.key === 'browser'
      ? compileError.text // the browser's own message
      : translate(`app.regex.${compileError.key}`, { ...compileError.args, _: REGEX_MESSAGES[compileError.key] })
    : null;
  const regex = pattern && !compileError ? new RegExp(pattern) : null;
  const matches = regex && sample ? regex.test(sample) : null;
  const hasError = fieldState.invalid && (fieldState.isTouched || formState.isSubmitted);
  // A required pattern left empty: Save is refused, and the field says why.
  const missing = hasError && isRequired && pattern.trim() === '';

  return (
    <div>
      {label && (
        <Label htmlFor={id} className="mb-1.5 block text-sm font-medium text-foreground">
          {label}
          {isRequired && <span className="text-destructive ml-0.5">*</span>}
        </Label>
      )}
      <Input
        id={id}
        type="text"
        placeholder="^[0-9]{10}$"
        value={pattern}
        onChange={(e) => field.onChange(e.target.value)}
        onBlur={field.onBlur}
        className={`font-mono ${hasError || compileError ? 'border-destructive' : ''}`}
      />
      {help && <p className="mt-1 text-xs text-muted-foreground">{help}</p>}
      {missing && <p className="mt-1 text-xs text-destructive">{translate('ra.validation.required')}</p>}
      {reason && (
        <p className="mt-1 text-xs text-destructive" data-i18n-key={compileError?.key === 'browser' ? undefined : `app.regex.${compileError?.key}`}>
          {translate('app.regex.error', { problem: reason, _: REGEX_MESSAGES.error })}
        </p>
      )}
      <div className="mt-2 flex items-center gap-2">
        <Input
          type="text"
          placeholder="test a sample..."
          value={sample}
          onChange={(e) => setSample(e.target.value)}
          className="flex-1"
          aria-label="sample text to test against pattern"
        />
        {matches === true && <Check className="w-4 h-4 text-success" aria-label="matches" />}
        {matches === false && <X className="w-4 h-4 text-destructive" aria-label="does not match" />}
      </div>
    </div>
  );
}
