import { DigitFormInput } from '../DigitFormInput';
import { ColorInput } from './ColorInput';
import { RegexInput } from './RegexInput';
import { ChipArrayInput } from './ChipArrayInput';
import { DurationMsInput } from './DurationMsInput';
import { BooleanInput } from './BooleanInput';
import { LocaleListInput } from './LocaleListInput';
import { JsonInput } from './JsonInput';
import { ReferenceSelectInput } from './ReferenceSelectInput';
import { ChannelGatewayInput } from './ChannelGatewayInput';
import type { FieldSpec } from '../schemaDescriptors/types';
import { required } from '../validation';

interface WidgetDispatchProps {
  spec: FieldSpec;
  source: string;
  /** Shown but not editable: the record's key on an edit screen, which mdms-v2 won't change. */
  readOnly?: boolean;
}

/** Pick a widget based on spec.widget. Falls back to a plain text input for
 *  anything unrecognized — the user asked for this explicitly: "drop any to
 *  simpler versions (only text edit maybe) that aren't working out."
 *  The source path is used as-is; react-hook-form natively traverses "a.b.c". */
export function WidgetForFieldSpec({ spec, source, readOnly = false }: WidgetDispatchProps) {
  const label = spec.label ?? source;
  const shared = { source, label };

  if (readOnly) {
    const numeric = spec.widget === 'integer' || spec.widget === 'number';
    return <DigitFormInput {...shared} type={numeric ? 'number' : 'text'} disabled help={spec.help} />;
  }

  switch (spec.widget) {
    case 'reference-select':
      // Falls back to text when the descriptor forgot the resource name — a
      // missing dropdown must never cost the operator the field itself.
      return spec.reference
        ? (
          <ReferenceSelectInput
            {...shared}
            help={spec.help}
            reference={spec.reference}
            optionValue={spec.optionValue}
            optionText={spec.optionText}
          />
        )
        : <DigitFormInput {...shared} type="text" help={spec.help} />;
    case 'color':
      return <ColorInput {...shared} help={spec.help} />;
    case 'regex':
      // An empty pattern compiles, so a required rule must be refused here: the forms read an empty one as no
      // rule at all and fall back to the deployment's pattern.
      return <RegexInput {...shared} help={spec.help} validate={spec.required ? required : undefined} />;
    case 'chip-array':
      return <ChipArrayInput {...shared} help={spec.help} />;
    case 'duration-ms':
      return <DurationMsInput {...shared} help={spec.help} min={spec.min} max={spec.max} />;
    case 'locale-list':
      return <LocaleListInput {...shared} help={spec.help} />;
    case 'json':
      return <JsonInput {...shared} help={spec.help} />;
    case 'channel-gateway':
      return <ChannelGatewayInput {...shared} help={spec.help} />;
    case 'boolean':
      return <BooleanInput {...shared} help={spec.help} whenUnset={spec.whenUnset} />;
    case 'integer':
    case 'number':
      return <DigitFormInput {...shared} type="number" help={spec.help} />;
    case 'textarea':
      // No dedicated textarea component yet; fall back to plain text. TODO.
      return <DigitFormInput {...shared} type="text" help={spec.help} />;
    case 'text':
    default:
      return <DigitFormInput {...shared} type="text" help={spec.help} />;
  }
}

export { ColorInput, RegexInput, ChipArrayInput, DurationMsInput, BooleanInput, LocaleListInput, JsonInput, ReferenceSelectInput, ChannelGatewayInput };
