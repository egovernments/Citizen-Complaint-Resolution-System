import Urls from "../atoms/urls";

// Which endpoint serves a complaint's workflow history.
//
// Every caller — citizen or employee — reads it through pgr-services'
// requester-filtered chronology endpoint, never the raw workflow search: the
// workflow service answers per tenant and business id with no notion of who owns
// the complaint, so only pgr-services can apply the complainant filter and, when
// record-level authorization is on, the employee scope (#2846). Employees get the
// same full history from it as from the raw search. Other modules' workflows are
// not complaints and stay on the raw search.
export const processSearchUrl = (moduleCode) => (moduleCode === "PGR" ? Urls.PGRChronology : Urls.WorkFlowProcessSearch);
