-- Tables pgr-services' migrations read but other DIGIT services own (mdms-v2, boundary-service,
-- egov-workflow-v2, egov-user). DDL only, copied from local-setup/db/full-dump.sql (pg_dump 16.12)
-- so the analytics materialized views in db/migration/main can be created on an empty database.

CREATE TABLE public.eg_mdms_data (
    id character varying(64) NOT NULL,
    tenantid character varying(255) NOT NULL,
    uniqueidentifier character varying(255) NOT NULL,
    schemacode character varying(255) NOT NULL,
    data jsonb NOT NULL,
    isactive boolean NOT NULL,
    createdby character varying(64),
    lastmodifiedby character varying(64),
    createdtime bigint,
    lastmodifiedtime bigint
);
CREATE TABLE public.boundary_relationship (
    id character varying(64),
    tenantid character varying(64) NOT NULL,
    code character varying(64) NOT NULL,
    hierarchytype character varying(64) NOT NULL,
    boundarytype character varying(64) NOT NULL,
    parent character varying(64),
    ancestralmaterializedpath text,
    createdtime bigint,
    createdby character varying(64),
    lastmodifiedtime bigint,
    lastmodifiedby character varying(64)
);
CREATE TABLE public.boundary_hierarchy (
    id character varying(64) NOT NULL,
    tenantid character varying(64) NOT NULL,
    hierarchytype character varying(64) NOT NULL,
    boundaryhierarchy jsonb NOT NULL,
    createdtime bigint,
    createdby character varying(64),
    lastmodifiedtime bigint,
    lastmodifiedby character varying(64)
);
CREATE TABLE public.eg_wf_state_v2 (
    uuid character varying(256) NOT NULL,
    tenantid character varying(256) NOT NULL,
    businessserviceid character varying(256) NOT NULL,
    state character varying(256),
    applicationstatus character varying(256),
    sla bigint,
    docuploadrequired boolean,
    isstartstate boolean,
    isterminatestate boolean,
    createdby character varying(256) NOT NULL,
    createdtime bigint,
    lastmodifiedby character varying(256) NOT NULL,
    lastmodifiedtime bigint,
    seq integer,
    isstateupdatable boolean
);
CREATE TABLE public.eg_wf_processinstance_v2 (
    id character varying(64),
    tenantid character varying(128),
    businessservice character varying(128),
    businessid character varying(128),
    action character varying(128),
    status character varying(128),
    comment character varying(1024),
    assigner character varying(128),
    assignee character varying(128),
    statesla bigint,
    previousstatus character varying(128),
    createdby character varying(64),
    lastmodifiedby character varying(64),
    createdtime bigint,
    lastmodifiedtime bigint,
    modulename character varying(64),
    businessservicesla bigint,
    rating smallint,
    escalated boolean DEFAULT false
);
CREATE TABLE public.eg_wf_businessservice_v2 (
    businessservice character varying(256) NOT NULL,
    business character varying(256) NOT NULL,
    tenantid character varying(256) NOT NULL,
    uuid character varying(256) NOT NULL,
    geturi character varying(1024),
    posturi character varying(1024),
    createdby character varying(256) NOT NULL,
    createdtime bigint,
    lastmodifiedby character varying(256) NOT NULL,
    lastmodifiedtime bigint,
    businessservicesla bigint
);
CREATE TABLE public.eg_wf_assignee_v2 (
    processinstanceid character varying(64),
    tenantid character varying(128),
    assignee character varying(128),
    createdby character varying(64),
    lastmodifiedby character varying(64),
    createdtime bigint,
    lastmodifiedtime bigint
);
CREATE TABLE public.eg_user (
    title character varying(8),
    salutation character varying(5),
    dob timestamp without time zone,
    locale character varying(16),
    username character varying(180) NOT NULL,
    password character varying(64) NOT NULL,
    pwdexpirydate timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    mobilenumber character varying(150),
    altcontactnumber character varying(150),
    emailid character varying(300),
    createddate timestamp without time zone,
    lastmodifieddate timestamp without time zone,
    createdby bigint,
    lastmodifiedby bigint,
    active boolean,
    name character varying(250),
    gender smallint,
    pan character varying(65),
    aadhaarnumber character varying(85),
    type character varying(50),
    version numeric DEFAULT 0,
    guardian character varying(250),
    guardianrelation character varying(32),
    signature character varying(36),
    accountlocked boolean DEFAULT false,
    bloodgroup character varying(32),
    photo character varying(36),
    identificationmark character varying(300),
    tenantid character varying(256) NOT NULL,
    id bigint NOT NULL,
    uuid character(36),
    accountlockeddate bigint,
    alternatemobilenumber character varying(50) DEFAULT NULL::character varying,
    countrycode character varying(10)
);
